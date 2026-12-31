# EMS architecture

What is built and deployed, as of release v0.7.0 (see [releases/v0.7.0.md](../releases/v0.7.0.md)).
Every statement here was checked against the code, `deploy/k8s` and `contracts/`. Where this page
summarises, the linked page is the authority.

- [Flows](flows.md): email verification, leave approval with compensation, letter generation and
  issue, and the delivery guarantees behind them.
- [Decisions (ADRs)](../adr/README.md): why it is built this way.
- [Limitations and deferred work](../limitations.md).
- [Handover](../README.md): running it, operating it, releasing it.

## System context

```mermaid
flowchart LR
    user["Employee, manager, HR, admin<br/>(browser)"]
    subgraph ems["EMS"]
        fe["ems-frontend<br/>Next.js app + BFF"]
        be["ems-backend<br/>API gateway + 10 services"]
    end
    smtp["SMTP relay"]
    s3["S3-compatible object storage"]
    ai["Anthropic API<br/>(optional, off by default)"]
    user -- "HTTPS, cookies only" --> fe
    fe -- "HTTP + Bearer token" --> be
    be -- "verification, welcome, leave e-mails" --> smtp
    be -- "presigned uploads/downloads,<br/>issued letters" --> s3
    user -. "presigned PUT/GET<br/>(direct, short-lived)" .-> s3
    be -. "letter drafts, only if enabled" .-> ai
```

## Containers

One Kubernetes namespace per environment (`ems-development`, `ems-staging`, `ems-production`;
[deployment.md](../deployment.md)). PostgreSQL and RabbitMQ run in their own namespaces under
operators ([postgres.md](../postgres.md), [rabbitmq.md](../rabbitmq.md)). Redis, object storage
and SMTP are external endpoints set per overlay.

```mermaid
flowchart TB
    ingress["Ingress controller<br/>(TLS)"]
    subgraph app["namespace ems-ENV"]
        fe["ems-frontend :3000"]
        assets["ems-frontend-assets :3000<br/>static files of current + previous build"]
        gw["api-gateway :8080<br/>JWT check, header swap, CORS, rate limit"]
        subgraph svc["domain services (private)"]
            id["identity :8081"]
            org["org :8084"]
            emp["employee :8083"]
            lv["leave :8085"]
            ts["timesheet :8086"]
            cl["claim :8087"]
            rec["recruitment :8088"]
            eng["engagement :8089"]
            doc["document :8090"]
            nt["notification :8091"]
        end
    end
    pg[("PostgreSQL<br/>CloudNativePG, 1 database per service")]
    mq[["RabbitMQ<br/>topic exchange ems.events"]]
    redis[("Redis<br/>rate limit + refresh tokens")]
    s3[("Object storage")]
    smtp["SMTP relay"]

    ingress --> fe
    ingress -- "/_next/static" --> assets
    fe --> gw
    gw --> svc
    gw -- "JWKS" --> id
    gw --> redis
    id --> redis
    svc --> pg
    svc -- "publish + consume" --> mq
    emp & cl & rec & doc --> s3
    nt --> smtp
```

The arrows are exactly the egress the network policies allow ([deployment.md, Network
policy](../deployment.md#network-policy)); nothing else can open a connection. Only the frontend may
reach the gateway, and only the gateway may reach a service's HTTP port.

## Services and data ownership

Each service owns one PostgreSQL database and is the only thing that connects to it, with its own
runtime and migrator logins ([postgres.md](../postgres.md#databases-logins-and-access)). A service
that needs another's data keeps a local projection fed by events. No service reads another's
database, and no service calls another over HTTP.

| Service | HTTP / management port | Database | Gateway prefixes | Owns | Projections it keeps | Also uses | Doc |
|---|---|---|---|---|---|---|---|
| api-gateway | 8080 / 18080 | – | (all below) | routing, token check, rate limit | – | Redis, identity JWKS | [README](../../README.md) |
| identity-service | 8081 / 18081 | `identity_db` | `/api/auth`, `/api/users` | users, credentials, roles, verification and reset tokens, signing keys | departments (from `department.*`) | Redis (refresh tokens) | [identity.md](../identity.md) |
| org-service | 8084 / 18084 | `org_db` | `/api/org`, `/api/departments`, `/api/designations`, `/api/teams`, `/api/projects` | departments, designations, teams, projects | – | – | [teams.md](../teams.md), [projects.md](../projects.md) |
| employee-service | 8083 / 18083 | `employee_db` | `/api/employees` | employee profiles, avatars | verified users, assignments | object storage | [employee-service.md](../employee-service.md) |
| leave-service | 8085 / 18085 | `leave_db` | `/api/leaves` | leave types, entitlements, ledger, reservations, requests, approval workflows, absence calendar | employees, assignments | – | [leave.md](../leave.md) |
| timesheet-service | 8086 / 18086 | `timesheet_db` | `/api/timesheets` | timesheets and their review | employees, assignments, projects, team members | – | [timesheets.md](../timesheets.md) |
| claim-service | 8087 / 18087 | `claim_db` | `/api/claims` | expense claims, receipts | employees, assignments | object storage | [claims.md](../claims.md) |
| recruitment-service | 8088 / 18088 | `recruitment_db` | `/api/recruitment` | vacancies, referrals, CVs | departments, verified users | object storage | [recruitment.md](../recruitment.md) |
| engagement-service | 8089 / 18089 | `engagement_db` | `/api/engagement` | events, goals, the dashboard read model | dashboard cards from leave, timesheet, claim, recruitment | – | [engagement.md](../engagement.md), [dashboard.md](../dashboard.md) |
| document-service | 8090 / 18090 | `document_db` | `/api/documents` | documents, letter requests, drafts, renders, issues | employees, assignments, profiles | object storage, Anthropic (optional) | [documents.md](../documents.md) |
| notification-service | 8091 / 18091 | `notification_db` | `/api/notifications` | in-app inbox, e-mail deliveries, templates | e-mail recipients (from `user.verified`) | SMTP | [notifications.md](../notifications.md) |

The frontend is the 12th deployable: `ems-frontend` plus `ems-frontend-assets`, which serves the
static files of the current and the previous build so a rolling update never 404s a script
([release-runbook.md, section 6](../release-runbook.md#6-frontend-during-deploy-and-rollback)).

Routes are identical in the development, staging and production profiles
(`api-gateway/src/main/resources/application-*.yml`). The management port serves only
`/actuator/health/*` and `/actuator/prometheus`; the gateway never routes it, and only the
monitoring namespace may reach it ([observability.md, Private endpoints](../observability.md#private-endpoints)).

## Authentication and the trust boundary

```mermaid
flowchart LR
    subgraph browser["Browser (untrusted)"]
        b["cookies: access + refresh<br/>HttpOnly, Secure, SameSite"]
    end
    subgraph bff["ems-frontend (BFF)"]
        r["/api/auth/* routes<br/>/api/[...path] proxy"]
    end
    subgraph private["Private network"]
        g["api-gateway<br/>verifies RS256 against JWKS"]
        s["domain service<br/>trusts X-User-Id, X-User-Roles"]
        i["identity-service<br/>signs tokens, serves JWKS"]
    end
    b -- "cookie" --> r
    r -- "Authorization: Bearer" --> g
    g -- "strips client X-User-*,<br/>sets X-User-Id / X-User-Roles" --> s
    g -. "GET /.well-known/jwks.json<br/>(cached 5 min)" .-> i
```

1. The browser never sees a token. The BFF's auth routes call identity-service and set the access
   and refresh tokens as HttpOnly cookies. Every other `/api/*` call goes through the BFF proxy,
   which turns the access cookie into `Authorization: Bearer` and drops the cookie header
   (frontend `app/api/[...path]/route.ts`).
2. The gateway is the **only** place a token is verified: RS256, keys from identity's JWKS, an
   unknown `kid` forces a refetch, and an unreachable key set fails closed (503, never 401 for a
   good token). It removes any `X-User-*` header the client sent and sets `X-User-Id` and
   `X-User-Roles` from the verified token.
3. Services authenticate on those two headers alone (`GatewayAuthenticationFilter` in
   ems-common), with method security for roles. They are therefore only safe while nothing but
   the gateway can reach them: that is what the network policies guarantee
   ([ADR 0002](../adr/0002-gateway-headers-private-network.md)).
4. Refresh tokens rotate on every use and are stored in Redis (`rt:{userId}:{jti}`); presenting
   one that was already redeemed revokes its whole family (`TOKEN_REUSE_DETECTED`). Roles are read at login and refresh, so a role change applies at
   the next refresh.
5. The gateway rate-limits per client IP (fixed window, 50 requests a minute, in Redis), keyed on
   the first `X-Forwarded-For` entry, and fails open if Redis is down
   ([performance.md, Clients and rate limits](../performance.md#clients-and-rate-limits)).

## Synchronous calls

The complete list. Anything not here is asynchronous.

| From | To | What | Failure behaviour |
|---|---|---|---|
| Browser | ems-frontend | pages, BFF routes | – |
| ems-frontend | api-gateway | every API call | gateway's 502/503/504 shown as errors |
| api-gateway | each service | the proxied request (2 s connect, 30 s read) | 502 `upstream_unavailable`, 504 `upstream_timeout` |
| api-gateway | identity-service | JWKS fetch, cached 5 minutes | fails closed: 503 |
| api-gateway, identity | Redis | rate limit counters; refresh tokens | limiter fails open; refresh fails |
| employee, claim, recruitment, document | object storage | presign, HEAD verify, read/write | 503 `storage_unavailable` |
| notification-service | SMTP relay | e-mails, from persisted delivery rows | retried with backoff; breaker after 5 failures |
| document-service | Anthropic API | AI draft, only if `LETTER_AI_ENABLED` | the job retries, then fails; the template generator always works |
| every service | PostgreSQL, RabbitMQ | its own database; publish and consume | [resilience.md](../resilience.md) |

Timeouts, retries and breakers for each are in [resilience.md](../resilience.md).

## Events

All events go through each producer's transactional outbox onto one topic exchange, `ems.events`,
with the event type as routing key. Each consuming service has its own queue
`<service>.q` with a retry queue and a parked queue (`QueueFactory` in ems-common). A message that
fails three deliveries is parked for an operator ([rabbitmq.md, Replay](../rabbitmq.md#replay)).

```mermaid
flowchart LR
    id[identity] -- "user.registered, user.verified,<br/>user.assignment.updated,<br/>password.reset.requested, password.changed" --> X
    org[org] -- "department.*, team.*, project.*" --> X
    emp[employee] -- "employee.profile.updated" --> X
    lv[leave] -- "leave.request.changed, leave.approved,<br/>leave.balance.restored, leave.balance.*" --> X
    ts[timesheet] -- "timesheet.submitted, timesheet.decided" --> X
    cl[claim] -- "claim.submitted, claim.approved,<br/>claim.rejected, claim.withdrawn" --> X
    rec[recruitment] -- "referral.submitted,<br/>referral.status-changed" --> X
    eng[engagement] -- "event.cancellation-notice,<br/>dashboard.rebuild.requested" --> X
    doc[document] -- "letter.requested, letter.reviewed,<br/>letter.cancelled, document.letter.issued" --> X
    X{{"ems.events<br/>(topic)"}}
    X --> qid["identity.q"]
    X --> qemp["employee.q"]
    X --> qlv["leave.q"]
    X --> qts["timesheet.q"]
    X --> qcl["claim.q"]
    X --> qrec["recruitment.q"]
    X --> qeng["engagement.q"]
    X --> qdoc["document.q"]
    X --> qnt["notification.q, notification.inbox.q,<br/>notification.leave.q, … (4 more)"]
```

Who consumes what (the bindings, from each service's `MessagingConfig` or consumer):

| Queue (service) | Bound to |
|---|---|
| `identity.q` | `user.*`, `department.created/renamed/deleted` |
| `employee.q` | `user.verified`, `user.registered`, `user.assignment.updated` |
| `leave.q` | `user.verified`, `user.assignment.updated`, `employee.profile.updated`, `leave.workflow.step` (its own saga commands), dashboard rebuild |
| `timesheet.q` | `user.verified`, `user.assignment.updated`, `employee.profile.updated`, `project.created/updated/deleted`, `team.member.added/removed`, dashboard rebuild |
| `claim.q` | `user.verified`, `user.assignment.updated`, `employee.profile.updated`, dashboard rebuild |
| `recruitment.q` | `department.created/renamed/deleted`, `user.verified`, dashboard rebuild |
| `document.q` | `user.verified`, `user.assignment.updated`, `employee.profile.updated` |
| `engagement.q` | the producers' lifecycle events, `dashboard.snapshot`, `dashboard.heartbeat` ([dashboard.md](../dashboard.md#event-schemas-consumed-engagementq-bindings)) |
| `notification.q` | `#` (account e-mails; everything else is acknowledged and ignored) |
| `notification.inbox.q` | leave, timesheet, claim, referral, event and letter events (in-app inbox) |
| `notification.leave.q`, `.timesheet.q`, `.claim.q`, `.recruitment.q`, `.engagement.q` | the domain event plus `user.verified` (recipient projection) |

org-service consumes nothing. The four events read across service boundaries are versioned with
JSON Schemas and checked on every PR: `leave.approved`, `leave.balance.restored`,
`user.assignment.updated` and `document.letter.issued` ([contracts.md](../contracts.md)). The
others are internal to a producer-consumer pair and are documented with their producer.

## Deployment shape

- **Images**: 12, built once on development, identified by digest in a release manifest; staging
  and production run the same digests ([cd.md](../cd.md)).
- **Replicas**: 1 of everything in development; staging runs 2 of the gateway, identity,
  frontend and assets service; production runs 2 of everything. Both have PodDisruptionBudgets
  (`deploy/k8s/overlays/*/kustomization.yaml`, `pdb.yaml`).
- **Per container**: 1 CPU, 768 MiB, JVM `MaxRAMPercentage=75`; Hikari pool 10 per replica
  ([performance.md](../performance.md#tuning-made-in-this-change-connection-pools)).
- **Migrations**: Flyway, as one Kubernetes Job per database before the rollout, expand then
  contract ([postgres.md, Migrations](../postgres.md#migrations)).
- **Secrets**: Sealed Secrets, one catalogue ([secrets.md](../secrets.md)).
