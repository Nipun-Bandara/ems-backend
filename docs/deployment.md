# Deployment environments — item 53

`deploy/k8s/overlays` turns the application base (`deploy/k8s/base`, item 52; see
`deploy/k8s/README.md`) into three environments: **development**, **staging** and
**production**. Each overlay patches the base. None copies its manifests.

```bash
kubectl kustomize deploy/k8s/overlays/staging                    # render
deploy/k8s/overlays/validate.py                                  # structural checks, all three
deploy/k8s/overlays/validate.py --deployable deploy/k8s/overlays/staging   # CD's gate
```

The repository does not deploy anything. Applying an overlay is CD's job (later cards), and only
after the deployable gate below passes.

## Layout

| Path | What it holds |
| --- | --- |
| `overlays/components/environment` | A Kustomize Component shared by all three environments. It adds the egress allowlist, narrows the entry points, adds the per-environment database names and the Gateway/HTTPRoutes. |
| `overlays/<env>/kustomization.yaml` | The environment's namespace, sizing, PDBs and image references, plus the patches that place its dependencies. |
| `overlays/<env>/namespace.yaml`, `quota.yaml` | The namespace and its Pod Security labels, the ResourceQuota and the LimitRange. |
| `overlays/<env>/environment.env` | The public host and the private dependency endpoints. Merged into ConfigMap `ems-endpoints`. |
| `overlays/<env>/runtime.env` | `EMS_ENVIRONMENT`, `EMS_DB_SUFFIX` and the trace sampling rate. Merged into ConfigMap `ems-runtime`. |
| `overlays/<env>/replacements.yaml` | Derives hostnames, CORS origins and mail links from `PUBLIC_HOST`. |
| `overlays/validate.py` | Render and policy checks, plus the deployable gate. |
| `overlays/verify/` | The disposable kind test (see the last section). Never applied to a real cluster. |

## Environments

| | development | staging | production |
| --- | --- | --- | --- |
| Namespace | `ems-development` | `ems-staging` | `ems-production` |
| Public host (`PUBLIC_HOST`) | `ems.dev.example.invalid` | `ems.staging.example.invalid` | `ems.example.invalid` |
| Replicas | 1 each | 2 for gateway, identity and frontend; 1 for the rest | 2 each |
| PodDisruptionBudgets | none (single replicas) | gateway, identity, frontend | all twelve |
| Spring requests / memory limit | 100m, 384Mi / 768Mi | 100m, 512Mi / 768Mi | 250m, 768Mi / 1Gi |
| Frontend requests / memory limit | 50m, 192Mi / 512Mi | 100m, 256Mi / 512Mi | 200m, 384Mi / 768Mi |
| ResourceQuota (requests CPU / memory / memory limits / pods) | 4 / 8Gi / 16Gi / 40 | 6 / 12Gi / 24Gi / 50 | 12 / 24Gi / 40Gi / 80 |
| Database suffix (`EMS_DB_SUFFIX`) | `_dev` | `_staging` | `_prod` |
| RabbitMQ vhost | `ems-development` | `ems-staging` | `ems-production` |
| PostgreSQL TLS | `require` | `require` | `verify-full` |
| Trace sampling | 1.0 | 0.5 | 0.1 |
| HSTS `max-age` | 1 day | 1 year | 2 years |

PDBs use `maxUnavailable: 1`, so a node drain always leaves one replica serving. A Deployment
with one replica gets no PDB, because a PDB would block the drain. `validate.py` enforces both
rules.

Production runs two replicas of every service, which is safe: every scheduled worker claims
its rows with `FOR UPDATE SKIP LOCKED` or a lease (the outbox, notification deliveries and the
document generation and render workers). Dashboard heartbeats are idempotent.

Every namespace enforces the `restricted` Pod Security Standard. The quotas allow no
PersistentVolumeClaims, LoadBalancers or NodePorts, because EMS stores nothing locally and the
only way in is the shared ingress controller. A LimitRange gives defaults to containers that
declare no resources, such as debug pods and jobs.

All `*.invalid` hosts, `*.example.invalid` endpoints and the RFC 5737 egress CIDRs are
placeholders. The infrastructure cards replace them. Until then, an overlay renders but is not
deployable (see [Validation](#validation)).

## HTTPS ingress

**Choice: Kubernetes Gateway API v1.7 (standard channel), implemented by Traefik Proxy v3.8.**

- **Gateway API, not the Ingress resource.** The Ingress API is frozen, and the
  community ingress-nginx controller has been retired. The Gateway API expresses the
  HTTPS-only listener, the HTTP→HTTPS redirect and the HSTS header as portable, standard
  filters.
- **Traefik.** It supports Gateway API v1.7.0, which its v3.8.3 provider targets. And by default
  it trusts no client-supplied `X-Forwarded-*` header: from an untrusted peer it deletes
  `X-Forwarded-For` and writes the real client address. The api-gateway's rate limiter keys on
  the left-most `X-Forwarded-For` (`RateLimitingFilter`), and the frontend's BFF forwards that
  header to it. Behind a proxy that only appended to the header, any client could pick its own
  rate-limit bucket.

### What each overlay creates

The `environment` component creates three objects:

- **`Gateway/ems`**, class `traefik`, with two listeners on `PUBLIC_HOST`:
  - `https`: port 8443 (Traefik's `websecure` entry point). It terminates TLS with the Secret
    `ems-tls` in the same namespace.
  - `http`: port 8000 (Traefik's `web` entry point).
  - Both accept routes from the same namespace only.
- **`HTTPRoute/ems-frontend`**, on the HTTPS listener: everything under `/` goes to `ems-frontend`
  on port 3000, with `Strict-Transport-Security` set on every response.
- **`HTTPRoute/ems-https-redirect`**, on the HTTP listener: a 301 to HTTPS. Nothing is served over
  plain HTTP.

**The gateway has no public route in any environment.** Browsers call the API only through the
frontend's BFF (`app/api/[...path]` and `app/api/auth/*`). The BFF runs server-side in the
frontend pods, attaches the access token from the httpOnly cookie, and reaches
`http://api-gateway:8080` inside the namespace. The NetworkPolicies enforce the same shape:

- `api-gateway` accepts traffic only from `ems-frontend` pods.
- `ems-frontend` accepts traffic only from the ingress controller's namespace.
- Domain services accept traffic only from `api-gateway`.
- Management ports accept traffic only from monitoring namespaces.

`validate.py` fails any overlay whose HTTPRoutes publish a backend other than `ems-frontend`. If
an external API client is ever needed, it gets its own host and its own reviewed HTTPRoute
limited to `/api`.

### Cluster prerequisites

1. **Gateway API CRDs v1.7.0** (standard channel), installed by the platform with
   `kubectl apply --server-side -f https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.7.0/standard-install.yaml`.
2. **Traefik v3.8**, with its Kubernetes Gateway provider enabled
   (`--providers.kubernetesgateway`), and:
   - entry points `web=:8000` and `websecure=:8443`;
   - a `GatewayClass` named `traefik` (controller `traefik.io/gateway-controller`);
   - its namespace labelled `ems.io/ingress-controller=true`, which is the only namespace the
     frontend accepts traffic from.

   Expose it with a LoadBalancer Service on 80/443. If that load balancer itself sets
   `X-Forwarded-For` (an L7 cloud LB), list only its address ranges in
   `forwardedHeaders.trustedIPs`. Never enable `forwardedHeaders.insecure`.
3. **TLS certificates.** Each namespace holds a `kubernetes.io/tls` Secret named **`ems-tls`**
   for its `PUBLIC_HOST`. It is issued by cert-manager (a `Certificate` from an ACME
   `ClusterIssuer`, HTTP-01 through this Gateway, or DNS-01) or synced from the secret store.
   The overlays reference the Secret and never create it.
4. **DNS.** One public A/AAAA (or CNAME) record per environment host, pointing at the Traefik
   load balancer. `STORAGE_PUBLIC_ENDPOINT` needs its own public HTTPS host, with CORS for the
   environment's origin, because browsers upload and download through signed URLs. The private
   dependency names (`postgres.<env>…`, `rabbitmq.<env>…`, …) resolve only inside the cluster
   or VPC.
5. **Monitoring.** The namespace that runs the OpenTelemetry collector and Prometheus is
   labelled `ems.io/monitoring=true`, and the collector listens on 4317/4318
   (`EMS_OTLP_ENDPOINT`).

Use distinct hostnames per environment. The session cookies are host-only (no `Domain`
attribute), so development and staging never see each other's sessions, even under a shared
parent domain.

## Cookies and security settings

Every environment runs the same production image. The frontend therefore always runs with
`NODE_ENV=production`, and its session cookies are always `Secure; HttpOnly; SameSite=Lax;
Path=/`, host-only (`app/lib/session.ts`). That is why **every environment, development
included, is HTTPS-only**. The redirect route and HSTS keep browsers there, and a plain-HTTP
deployment would simply never keep a session.

Further per-environment settings:

- **Origins:** `ALLOWED_ORIGINS` (gateway CORS), `STORAGE_ALLOWED_ORIGINS` (bucket CORS) and
  `FRONTEND_URL` (links in verification and reset mail) are all derived from `PUBLIC_HOST`.
  They are always `https://`, and `validate.py` checks that they agree.
- **JWKS:** the URL stays internal: `JWKS_URI=http://identity-service:8081/.well-known/jwks.json`
  resolves inside each namespace, so every environment's gateway verifies tokens against that
  environment's own identity-service and its own `identity-jwt` keypair. A token issued in
  staging is meaningless in production.
- **Broker:** RabbitMQ uses TLS (port 5671, `SPRING_RABBITMQ_SSL_ENABLED=true`) in all three
  overlays.
- **AI drafting:** document-service keeps `LETTER_AI_ENABLED=false` from the base. Enabling it
  in an environment also needs an egress rule to the API host, which is not in these overlays.

## Isolation between environments

A separate namespace isolates the Kubernetes objects. It does nothing for a PostgreSQL server or
a RabbitMQ broker that two environments share. Each dependency is isolated as follows:

| Dependency | May be shared between environments? | How environments are kept apart |
| --- | --- | --- |
| PostgreSQL server | Yes | Database names carry the suffix (`identity_db_dev`, `identity_db_staging`, `identity_db_prod`, …; patched into every service's `DB_URL`). Each environment has its own logins, which own only that environment's databases, with `CONNECT` revoked from `PUBLIC`. Production should still get its own server. |
| RabbitMQ broker | Yes | One vhost per environment (`SPRING_RABBITMQ_VIRTUAL_HOST`), with a per-environment user that has permissions on that vhost only. Exchange and queue names are fixed in ems-common, so the vhost is the whole boundary. |
| Redis | **No** | The services' keys are fixed (`rt:{userId}:{jti}`, the rate-limit counters) and the application config sets no key prefix or database index. Each environment needs its own instance. |
| Object storage | **No** | The bucket names `ems-avatars`, `ems-documents` and `ems-attachments` are constants in the services. Each environment needs its own S3 account or MinIO deployment, with its own credentials and public endpoint. |
| SMTP relay | Yes | The relay is outbound only. `MAIL_FROM` is per environment. |
| Credentials | **Never** | Every Secret below is per namespace and per environment. |

Secrets each namespace must hold before deployment (created from the secret store, never from
this repository):

- `<service>-db`, one for each of the ten database services;
- `ems-rabbitmq`, `ems-storage`, `identity-jwt` and `ems-tls`;
- optionally `notification-smtp` and `document-letter-ai`.

Their keys are listed in `deploy/k8s/README.md`.

## Network policy

On top of the base's ingress rules, every overlay adds the policies below. Kubelet probes are not
affected.

| Policy | Pods | Allows |
| --- | --- | --- |
| `default-deny-egress` | all | nothing |
| `egress-dns` | all | kube-dns in `kube-system`, 53/UDP+TCP |
| `egress-frontend-to-gateway` | frontend | `api-gateway:8080` |
| `egress-gateway-to-services` | gateway | domain services' `http` port (routing and JWKS) |
| `egress-telemetry` | gateway and domain services | namespaces labelled `ems.io/monitoring=true`, 4317/4318 |
| `egress-postgres` | domain services | the environment's PostgreSQL, 5432 |
| `egress-rabbitmq` | domain services | the environment's RabbitMQ, 5671/5672 |
| `egress-redis` | gateway, identity | the environment's Redis, 6379 |
| `egress-storage` | employee, claim, recruitment, document | the environment's object storage, 443/9000 |
| `egress-smtp` | notification | the SMTP relay, 587 (1025 for a test sink) |
| `api-gateway-ingress` (narrowed) | gateway | only from `ems-frontend` pods |
| `ems-frontend-ingress` (narrowed) | frontend | only from namespaces labelled `ems.io/ingress-controller=true` |

Each environment sets its dependency destinations in a patch in its own `kustomization.yaml`:
one `ipBlock` per dependency, or a namespace/pod selector if the dependency runs in-cluster.
Nothing else gets outbound access. In particular, no pod can reach another environment's
namespace or the internet.

## Image and configuration promotion contract

This is the interface the CD cards consume.

1. **Build once.** CI builds every image once per commit on `development` and pushes it to the
   registry as `<registry>/ems/<app>`. Its digest goes into the release manifest (later card).
   Images are never rebuilt for another environment.
2. **CD writes only `images:`.** In an overlay, the `images:` block is the only part CD writes,
   and every entry is a digest:
   `kustomize edit set image ems/<app>=<registry>/ems/<app>@sha256:<digest>`.
   Everything else in an overlay is configuration, and is changed only by a reviewed pull
   request.
3. **Promotion copies digests.**
   - development ← the latest successful `development` build;
   - staging ← development's `images:` block, unchanged;
   - production ← staging's `images:` block, unchanged.

   A digest reaches production only after it has run in staging.
4. **Configuration follows the branches.** Each environment deploys from its own branch:
   - development from `development`;
   - staging from `staging`;
   - production from `main`.

   These are the branches CI already gates. A change to the base, the component or an overlay
   is promoted by merging `development` → `staging` → `main`.
5. **The gate.** Before applying, CD runs, in order:
   - `deploy/k8s/overlays/validate.py --deployable deploy/k8s/overlays/<env>`;
   - a server-side dry run (`kubectl apply --dry-run=server -k …`);
   - a check that every Secret named above exists in the namespace.

   Any failure stops the deployment.
6. **Record.** For each deployment, CD records the environment, git commit, overlay path and the
   rendered image digests.

## Validation

`validate.py` renders each overlay with `kubectl kustomize`. It needs PyYAML.

**Structural checks** run on every overlay and must pass on every commit:

- exactly one Namespace, enforcing `restricted`, with every object inside it;
- no Secret rendered from the repository, no credential-like ConfigMap key, and no literal value
  for a credential-like env var;
- a ResourceQuota and a LimitRange;
- every Deployment runs as non-root, has all three probes, requests and a memory limit, and an
  explicit image tag (never `latest`);
- a PDB for exactly the Deployments with two or more replicas;
- the default-deny ingress and egress policies are present, DNS egress is present, the
  domain-service rule is present, and the entry points are narrowed;
- the HTTPRoutes publish only `ems-frontend`, and the Gateway has an HTTPS listener with a
  certificate;
- the origins are exactly `https://PUBLIC_HOST`;
- a database suffix and a vhost are set, and PostgreSQL TLS is required.

**`--deployable`** adds:

- no `.invalid` or `example.*` value anywhere;
- no RFC 5737 documentation CIDR in an egress policy;
- every image pinned by `@sha256:` digest.

As committed, all three overlays pass the structural checks. **Production is refused as
deployable** until its hosts, endpoints, CIDRs and digests are real.

## Verifying in a disposable cluster

```bash
deploy/k8s/verify/verify.sh                   # item 52: builds the ems/* images
deploy/k8s/overlays/verify/verify.sh          # this card
deploy/k8s/overlays/verify/verify.sh --keep   # leave the kind cluster "ems-overlays" up
```

The script runs the **real** development and staging overlays side by side in kind, behind
Traefik and the Gateway API. A thin test layer (`verify/development`, `verify/staging`)
changes only:

- local images;
- a `*.verify.test` host with a self-signed certificate;
- per-run test credentials;
- the dependency destinations, pointed at `ems-test-deps`;
- a smaller footprint: gateway, identity, notification and frontend only.

PostgreSQL, RabbitMQ and MailHog are deliberately shared between the two environments. Redis
and MinIO are per environment.

It checks the following:

- all three overlays validate structurally and pass a server-side dry run, including the Gateway
  API schemas;
- production as committed is refused by the deployable gate, a completed production fixture
  passes it, and tampered fixtures are rejected (a plaintext Secret, a literal password, a public
  gateway route, an open gateway policy);
- HTTP redirects to HTTPS and HSTS is sent;
- over TLS, per environment: register → verification mail → verify → login (two `Secure`,
  `HttpOnly` cookies) → `/api/auth/me` → refresh (the refresh token rotates) → `/api/auth/me`;
- isolation on the shared servers:
  - a development account cannot log in to staging;
  - each environment's login cannot connect to the other's databases, and the user row exists
    only in its own database;
  - each RabbitMQ user has permissions on its own vhost only, and each vhost has its own
    consumers;
  - each registration mail is sent once, by its own environment;
  - each environment's storage credentials are rejected by the other's storage;
- egress: development pods cannot reach staging's Redis, storage or gateway, or the internet,
  but can reach their own dependencies;
- exposure:
  - `/actuator/*` is not served publicly;
  - the ingress has no route for internal service hostnames;
  - the ingress controller's namespace can reach the frontend but not the gateway, the domain
    services or any management port;
  - forged `X-Forwarded-For` values do not escape the gateway's per-client rate limit.

## Known limitations and follow-ups

- **BFF auth calls share one rate-limit bucket per frontend pod (pre-existing, ems-frontend).**
  The catch-all BFF route forwards the client's `X-Forwarded-For` to the gateway, but the auth
  route handlers (`callGateway` in `app/lib/session.ts`: login, register, refresh, me) do not.
  The gateway therefore counts all users' auth calls against the frontend pod's own address, at
  50 per minute. `callGateway` should forward the edge-set `X-Forwarded-For` before production
  traffic.
- **Login reveals whether an account exists (pre-existing, identity-service).** An unknown email
  answers `400 User not found`, which differs from a wrong password. That lets anyone on the
  public host enumerate accounts. Answer both cases identically before production exposure.
- **Placeholders remain** for hosts, dependency endpoints, egress CIDRs and the registry. The
  infrastructure, registry and DNS cards must decide them before any overlay passes
  `--deployable`.
- **cert-manager is not installed by these overlays.** Only the `ems-tls` Secret reference is
  fixed.
