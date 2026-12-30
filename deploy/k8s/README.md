# Kubernetes application base — item 52

`deploy/k8s/base` is a Kustomize base for every implemented EMS application: the api-gateway,
the ten domain services and the frontend (built from `ems-frontend`). It is not applied on its
own. An overlay sets the namespace, image digests, dependency endpoints and Secrets; the
infrastructure cards that follow add brokers, databases, storage, ingress and the release
manifest.

```bash
kubectl kustomize deploy/k8s/base          # render
kubectl apply -k deploy/k8s/overlays/<env> # apply, from an overlay (not part of this card)
```

`deploy/k8s/verify` is a disposable-cluster harness that applies the base with throwaway test
dependencies and checks probes, shutdown and network isolation. It is described at the end.

## What is in the base

| Application | Image | App port | Management port | Component label |
| --- | --- | --- | --- | --- |
| api-gateway | `ems/api-gateway` | 8080 | 18080 | `gateway` |
| identity-service | `ems/identity-service` | 8081 | 18081 | `domain-service` |
| employee-service | `ems/employee-service` | 8083 | 18083 | `domain-service` |
| org-service | `ems/org-service` | 8084 | 18084 | `domain-service` |
| leave-service | `ems/leave-service` | 8085 | 18085 | `domain-service` |
| timesheet-service | `ems/timesheet-service` | 8086 | 18086 | `domain-service` |
| claim-service | `ems/claim-service` | 8087 | 18087 | `domain-service` |
| recruitment-service | `ems/recruitment-service` | 8088 | 18088 | `domain-service` |
| engagement-service | `ems/engagement-service` | 8089 | 18089 | `domain-service` |
| document-service | `ems/document-service` | 8090 | 18090 | `domain-service` |
| notification-service | `ems/notification-service` | 8091 | 18091 | `domain-service` |
| ems-frontend | `ems/ems-frontend` | 3000 | — | `frontend` |

The ports are the existing `server.port` and `MANAGEMENT_PORT` values; nothing was renumbered.
Each application gets a Deployment, a ClusterIP Service and its own ServiceAccount. No workload
calls the Kubernetes API, so no token is mounted and no Role is bound.

Every pod:

- runs as a fixed non-root uid (10001 for Spring services, 1000 for the frontend) with
  `runAsNonRoot`, a read-only root filesystem, no privilege escalation, all capabilities dropped
  and the `RuntimeDefault` seccomp profile. It is compatible with the `restricted` Pod Security
  Standard. The only writable paths are size-limited `emptyDir`s for `/tmp` and, on the
  frontend, `.next/cache`. Uploads cannot land on local disk: files go to object storage through
  signed URLs (docs/file-storage.md).
- has `enableServiceLinks: false`. Otherwise a Service named, say, `redis` in the same namespace
  would inject `REDIS_PORT=tcp://…` and override the Spring property of that name.
- uses a `RollingUpdate` with `maxUnavailable: 0`, so a rollout never drops below the current
  replica count.

Requests and limits: Spring services request 100m CPU and 512Mi memory, with limits of 1 CPU and
768Mi. The JVM sizes its heap at 75% of the limit (`-XX:MaxRAMPercentage=75`) and exits on
OOM so that Kubernetes restarts it. The frontend requests 100m/256Mi, with limits of 1 CPU and 512Mi. These
are starting points; size them per environment from the Grafana dashboards (docs/observability.md).

## Images

### Backend

Each module has a `Dockerfile` that packages the jar Maven already built:

```bash
mvn -B package -DskipTests                       # all modules, from the repo root
docker build -t ems/employee-service:<version> employee-service
```

- **Base image:** `eclipse-temurin:21.0.13.1_2-jre-noble` (JRE only), pinned to a patch
  release through the `JAVA_IMAGE` build argument.
- **Layers:** the jar is unpacked with Spring Boot's `jarmode=tools extract --layers`, so
  dependencies, the loader, snapshot dependencies (ems-common) and application classes each get
  their own image layer.
- **User:** an unprivileged `ems` user with uid/gid 10001 and no shell.
- **Configuration:** `SPRING_PROFILES_ACTIVE=production` is the image default, so a container
  never falls back to the `development` profile in `application.yml`. The image holds no `.env`
  file and no credential. Everything else is set by the environment.
- **Shutdown:** the entrypoint is `java` in exec form, so the JVM is PID 1 and receives SIGTERM
  itself.

The three modules that had no Dockerfile (api-gateway, identity-service, notification-service)
now have one. The eight existing ones changed shape. Each is still built from the module
directory with `JAR_FILE` pointing at the packaged jar, so the build command is unchanged.

### Frontend

`ems-frontend/Dockerfile` follows the installed Next.js 16 deployment guide
(`node_modules/next/dist/docs/01-app/01-getting-started/17-deploying.md`, `02-guides/self-hosting.md`):

- a `next start` Node.js server on `node:24.21.0-bookworm-slim`, matching the toolchain;
- built with `npm ci` and `next build`, with dev dependencies pruned afterwards;
- runs as the image's `node` user (uid 1000);
- `NODE_ENV=production`.

The `standalone` output would make a smaller image, but it needs a `next.config.ts` change that
is outside this card. It is a drop-in follow-up.

- **Runtime configuration:** `GATEWAY_INTERNAL_URL` sets the BFF's server-side hop to the
  gateway. No `NEXT_PUBLIC_*` value is read in the browser bundle, so one image serves every
  environment.
- **Cookies:** under `NODE_ENV=production` the session cookies are `Secure`, `HttpOnly` and
  `SameSite=Lax` (`app/lib/session.ts`). Browsers must therefore reach the frontend over HTTPS.
  TLS terminates at the ingress, and plain HTTP would silently fail to keep a session.
- **Health:** `GET /healthz` (`app/healthz/route.ts`) answers `{"status":"UP"}` from the Node
  process alone. It calls no gateway and needs no session.

## Probes and shutdown

Spring services expose Boot's probe groups on the management port (ems-common enables them):

| Probe | Path | Timing | Purpose |
| --- | --- | --- | --- |
| startup | `/actuator/health/liveness` | every 5s, up to 36 failures (3 min) | Covers context start, Flyway migrations and broker topology. Liveness and readiness wait until it passes, so a slow first migration is not killed. |
| liveness | `/actuator/health/liveness` | every 10s, 3 failures | Fails only when Boot reports the application broken. External dependencies are deliberately left out: a database outage must not restart every pod. |
| readiness | `/actuator/health/readiness` | every 5s, 3 failures | Goes `UP` after `ApplicationReadyEvent`. It turns `OUT_OF_SERVICE` as soon as shutdown begins, so the pod leaves its Service before it stops accepting connections. |

The frontend uses `/healthz` for all three, with a shorter startup window.

Shutdown runs in this order (`terminationGracePeriodSeconds`: 45s for Spring services, 40s for
the frontend):

1. **preStop `sleep 10`.** The pod keeps serving while its endpoint removal reaches every
   kube-proxy and the gateway's connection pool.
2. **SIGTERM.** Spring Boot graceful shutdown starts: `SERVER_SHUTDOWN=graceful` and
   `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=20s`, both set explicitly in `ems-runtime`. New
   connections are refused and in-flight requests finish. Schedulers, the outbox poller and
   Rabbit listeners stop with the context. An unpublished outbox row stays in the table, and
   another replica or the next start claims it with `FOR UPDATE SKIP LOCKED`. Next.js likewise
   finishes in-flight requests on SIGTERM.
3. **SIGKILL** only if the grace period runs out.

## Configuration and Secrets

Two generated ConfigMaps go into every Spring service through `envFrom`. Their names are
hash-suffixed, so a change rolls the pods.

- **`ems-runtime`** (`base/config/runtime.env`): the profile, graceful shutdown, `EMS_ENVIRONMENT`,
  trace sampling and organisation timezone. It also overrides the production profiles' Hikari
  sizing (100 max / 30 idle per instance becomes 10 / 2 per pod) and their SQL logging (now off).
- **`ems-endpoints`** (`base/config/endpoints.env`): the PostgreSQL, RabbitMQ, Redis, object
  storage and SMTP endpoints, and the public frontend origin used for CORS and mail links. Every
  value is a placeholder under the reserved `.invalid` TLD. An overlay must replace them all
  (`configMapGenerator` with `behavior: merge`); a forgotten one fails on DNS rather than
  reaching something unintended.

`DB_URL` is assembled per service as
`jdbc:postgresql://${POSTGRES_HOST}:${POSTGRES_PORT}/<service>_db?sslmode=${POSTGRES_SSLMODE}`.
Spring resolves the placeholders at startup. Each service connects only to its own database,
with its own credentials.

The base references these Secrets and never creates them. Create them per environment from
your secret store, and never commit them.

| Secret | Keys | Used by |
| --- | --- | --- |
| `<service>-db` (one per database service) | `username`, `password` | identity, employee, org, leave, timesheet, claim, recruitment, engagement, document, notification |
| `ems-rabbitmq` | `username`, `password` | every service except the gateway (`ems.messaging.enabled=false`) |
| `ems-storage` | `access-key`, `secret-key` | employee, claim, recruitment, document |
| `identity-jwt` | `jwt-private.pem`, `jwt-public.pem` | identity-service, mounted read-only at `/var/run/secrets/ems/jwt` |
| `notification-smtp` (optional) | `username`, `password` | notification-service |
| `document-letter-ai` (optional) | `api-key` | document-service. `LETTER_AI_ENABLED` is `false` in the base. |

A missing required Secret stops the pod at `CreateContainerConfigError` instead of letting it
start half-configured. Every replica of identity-service must mount the same `identity-jwt`
keypair; generate it with the `openssl` commands in `identity-service/.env.example`.

## Network isolation

The gateway verifies the JWT, then replaces any client-supplied `X-User-Id` / `X-User-Roles` with
the verified identity. It strips them on public routes. Domain services authenticate on those
headers alone (ems-common `GatewayAuthenticationFilter`). **Any pod that can reach a domain
service directly can therefore impersonate any user.** The base closes that path with
NetworkPolicies (`base/network-policies`):

| Policy | Selects | Allows |
| --- | --- | --- |
| `default-deny-ingress` | every pod in the namespace | nothing |
| `ems-frontend-ingress` | frontend | port `http` (3000) from anywhere |
| `api-gateway-ingress` | gateway | port `http` (8080) from anywhere |
| `domain-services-from-gateway` | `component=domain-service` | port `http` from `api-gateway` pods only |
| `management-from-monitoring` | gateway and domain services | port `management` from namespaces labelled `ems.io/monitoring=true` |

Only the gateway and the frontend are entry points. The frontend reaches domain services only
through the gateway. Domain services never call each other over HTTP; they exchange events
through RabbitMQ, which is outbound traffic and unaffected by these ingress policies.

Things an overlay or the cluster must still provide:

- **Narrow the entry points.** Restrict `from` on the two entry-point policies to the ingress
  controller's namespace. Expose only the frontend (and the gateway, if clients call it directly)
  through the Ingress or Gateway API.
- **Overwrite `X-Forwarded-For` at the edge.** The gateway's rate limiter keys on the
  left-most `X-Forwarded-For` entry (`RateLimitingFilter`). The ingress in front of it must
  replace, not append to, a client-supplied value. Otherwise a client can choose its own
  rate-limit bucket.
- **Lock down pod creation.** Pod labels are what the policies trust. Only the deployment
  pipeline may create pods in the namespace, or pods labelled
  `app.kubernetes.io/name: api-gateway` (RBAC, plus admission policy if needed).
- **Egress.** The base sets no egress policy, because the addresses of the external databases,
  broker, storage, SMTP relay and AI API differ per environment. Add an egress allowlist with the
  infrastructure cards: DNS, the dependency CIDRs or namespaces, and gateway → domain services.
- **Monitoring.** Label the Prometheus namespace `ems.io/monitoring=true`.

## Cluster capabilities required

- **Kubernetes 1.29 or later.** Uses sidecar-free `startupProbe` and named-port NetworkPolicies,
  and the `restricted` Pod Security Standard is recommended on the namespace
  (`pod-security.kubernetes.io/enforce: restricted`).
- **A CNI that enforces NetworkPolicy, including named ports.** Calico, Cilium, and kind's
  kindnet from v0.24 all qualify. Flannel alone does not, and without enforcement the isolation
  above silently does not exist. On these CNIs kubelet probes are node-originated and are allowed
  despite `default-deny-ingress`; verify this on any other CNI.
- **Kustomize 5.x** (`kubectl kustomize`, built into kubectl 1.27+), for `labels` with
  `includeTemplates`.
- **A registry** the nodes can pull `ems/*` images from. The release overlay rewrites the image
  names and pins digests.
- **An ingress controller or Gateway API implementation** with TLS termination, for the frontend
  (and optionally the gateway).
- **metrics-server** for `kubectl top`, and any later HPA. Not required by the base.

## External prerequisites (not provisioned here)

| Dependency | Needed by | Notes |
| --- | --- | --- |
| PostgreSQL 17 with the per-service databases from `db/init.sql`, one login per service | all but gateway | TLS (`POSTGRES_SSLMODE=require`). Size `max_connections` for replicas × 10 per service. Flyway migrates on startup. |
| RabbitMQ 4 | all but gateway | Topology is declared by the services themselves. Per-service users are recommended over the shared `ems-rabbitmq` Secret. |
| Redis 7 | gateway, identity | No auth is configured by the current application config. Keep it on a private network. |
| S3-compatible object storage | employee, claim, recruitment, document | Buckets `ems-avatars`, `ems-documents` and `ems-attachments` are created on startup if absent; see docs/file-storage.md for the IAM actions. `STORAGE_PUBLIC_ENDPOINT` must resolve publicly over HTTPS, because browsers upload and download through signed URLs. |
| SMTP relay | notification | STARTTLS on 587 by default. |
| Anthropic API (optional) | document | Only if `LETTER_AI_ENABLED=true`. Needs outbound HTTPS. |
| OTLP collector (optional) | all | Set `EMS_OTLP_ENDPOINT` in an overlay; unset, spans are not exported. |

### DNS and TLS

- **Frontend hostname** (for example `ems.<domain>`): public DNS → ingress. It needs a TLS
  certificate, because the session cookies are `Secure`. Its origin is the value of
  `ALLOWED_ORIGINS`, `STORAGE_ALLOWED_ORIGINS` and `FRONTEND_URL`.
- **Gateway hostname** (optional): only if clients other than the frontend's BFF call the API.
  The BFF reaches the gateway in-cluster at `http://api-gateway:8080`.
- **Storage hostname**: public DNS and TLS for `STORAGE_PUBLIC_ENDPOINT`, with CORS for the
  frontend origin.
- **Email links** in verification and password-reset mail point at `FRONTEND_URL`, so it must be
  the public HTTPS origin.

## Verifying in a disposable cluster

`deploy/k8s/verify` runs the checks below in a throwaway [kind](https://kind.sigs.k8s.io/)
cluster. It uses kind's default kindnet CNI, which enforces NetworkPolicy.

```bash
deploy/k8s/verify/verify.sh            # build, create cluster, apply, test
deploy/k8s/verify/verify.sh --keep     # leave the cluster up afterwards
kind delete cluster --name ems-verify  # clean up a kept cluster
```

It needs Docker, kind 0.24 or later and kubectl, plus enough memory for the selected services
(about 600Mi per Spring service). `VERIFY_SERVICES` picks which ones run; it defaults to the
gateway, identity, employee and notification services plus the frontend. Every image is
still built and started at least once.

- **Test dependencies.** PostgreSQL, RabbitMQ, Redis, MinIO and MailHog run in the `ems-deps`
  namespace with test-only credentials, created by the script (`deps.yaml`).
- **Overlay.** `verify/overlay` points `ems-endpoints` at them and creates the Secrets. It
  generates a JWT keypair under `verify/.work/`, which is gitignored.

The script checks:

1. The base renders, and every object passes a server-side dry run.
2. All selected pods become Ready. Startup gates liveness, and readiness goes `OUT_OF_SERVICE`
   on shutdown.
3. Traffic through the gateway works: register, then log in through the frontend's BFF.
   Messaging works too: the registration event reaches notification-service and the
   verification mail arrives in MailHog. Storage works: employee-service creates its buckets in
   MinIO.
4. An untrusted pod in the namespace cannot connect to a domain service's application or
   management port, even with forged `X-User-Id` headers. The same forged headers sent through
   the gateway are replaced, so the request is rejected as unauthenticated.
5. Graceful shutdown: a rolling restart of employee-service under continuous load through
   the gateway fails no request, and the old pod logs Spring's graceful shutdown. A rolling
   restart of the frontend under page load fails no request either.
