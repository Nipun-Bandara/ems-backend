# Operations handbook

Where every operational procedure lives, what EMS depends on, and what has actually been
demonstrated. This page is an index: each procedure is maintained in the linked page, next to
the configuration it operates.

## Find a procedure

| I need to… | Go to | Tool or command |
|---|---|---|
| **Restore a database** to a point in time | [postgres.md, Restore](postgres.md#restore) | `kubectl apply -k` a copy of `deploy/platform/postgres/restore/` (always into a new, isolated cluster) |
| Replace a broken database with a restored copy | [postgres.md, Restore](postgres.md#restore) (last paragraph) | stop the app, final backup, repoint `POSTGRES_HOST` |
| **Replay parked messages** | [rabbitmq.md, Replay](rabbitmq.md#replay) | `deploy/platform/rabbitmq/tools/replay-parked.sh <env> inspect|replay <svc>.parked …` |
| Republish exhausted outbox rows | [observability.md, Outbox exhausted](observability.md#outbox-exhausted) | SQL reset of `attempts` after fixing the cause |
| Handle a broker outage, node loss or alarm | [rabbitmq.md, Runbooks](rabbitmq.md#runbooks) | – |
| Handle a database failover | [postgres.md, Clusters and availability](postgres.md#clusters-and-availability) | automatic; about 30 s of write unavailability measured |
| React to an alert | [observability.md, Alerts](observability.md#alerts) | Grafana, Loki, Tempo |
| **Deploy a release** | [cd.md, Deploying](cd.md#deploying-deploysh) (development), [cd.md, Staging](cd.md#staging-promoting-a-tested-release), [release-runbook.md](release-runbook.md) (production) | GitHub workflows; `deploy/release/deploy.sh` |
| **Roll back a release** | [release-runbook.md, Rollback](release-runbook.md#5-rollback) | workflow *Production* in rollback mode, or `deploy.sh --rollback` |
| Recover from a failed deploy | [release-runbook.md, When a deploy fails](release-runbook.md#3-when-a-deploy-fails) | – |
| Check schema compatibility before a rollback | [release-runbook.md, Schema compatibility](release-runbook.md#4-schema-compatibility) | the rollback plan (reader) |
| Rotate a credential | [secrets.md, Rotating credentials](secrets.md#rotating-credentials) | `deploy/secrets/seal.py`, `kubectl rollout restart` |
| Rotate the token signing key | [secrets.md, Rotating the signing key](secrets.md#rotating-the-signing-key) | `seal.py` (overlapping key sets) |
| Back up or rotate the sealing key | [secrets.md, Sealing keys](secrets.md#sealing-keys) | `deploy/platform/sealed-secrets/controller/keys.sh backup|restore` |
| Rebuild the dashboard read model | [dashboard.md, Bootstrap and rebuild protocol](dashboard.md#bootstrap-and-rebuild-protocol) | admin rebuild endpoint |
| Bring existing employees into leave | [leave.md, Idempotent bootstrap and reconciliation](leave.md#idempotent-bootstrap-and-reconciliation) | `/api/leaves/admin/employees` reconciliation |
| Create the first administrator | [identity.md](identity.md#bootstrapping-the-first-system_admin) | one SQL insert per environment |
| Measure capacity again | [performance.md](performance.md) | `load-tests/run.sh` |

## Dependencies

Everything EMS needs to run, and what happens without it. **Mandatory** means a service fails its
readiness check or its core function without it.

| Dependency | Version (pinned where it matters) | Used by | Mandatory? | Without it |
|---|---|---|---|---|
| PostgreSQL | 17 (`cloudnative-pg/postgresql:17.12` in clusters; `postgres:17` locally), CloudNativePG operator 1.31.0, Barman Cloud plugin 0.16.0 | every domain service | yes | the service is unready |
| RabbitMQ | 4.x (`rabbitmq:4.3.9-management` in clusters), cluster operator 2.23.3, topology operator 1.20.6 | every domain service | for events; **not** for API calls | requests succeed, events wait in the outbox ([performance.md](performance.md#disruption-and-recovery-reference-session)) |
| Redis | 7 | api-gateway, identity | for sign-in refresh | rate limit fails open; refresh and logout fail; access tokens still work |
| S3-compatible object storage | AWS S3 or MinIO (local: pinned `dappros/minio` digest) | employee, claim, recruitment, document | for files | upload, download and issue return 503 `storage_unavailable`; employee-service refuses to start without it |
| SMTP relay | any; MailHog locally | notification | for e-mail | deliveries stay pending and retry; nothing else is affected |
| Sealed Secrets controller | 0.41.2 (`deploy/platform/sealed-secrets/controller/versions.env`, checksum-verified) | the cluster | yes, to deploy | Secrets cannot be decrypted |
| Gateway API controller with TLS | any Gateway API implementation (the overlays create a `Gateway` and `HTTPRoute`s); Traefik in the kind rehearsal | the cluster | yes | no external access |
| Anthropic API | `claude-opus-5-6` by default | document | **no**, off by default | the template generator is used |
| Observability stack | OpenTelemetry Collector 0.167.0, Prometheus 3.17.0, Loki 3.6.24, Tempo 2.10.11, Grafana 13.4.1 | operators | no | no dashboards or alerts; services run normally |
| Java runtime | 21 (Spring Boot 4.0.11, Spring Cloud 2025.1.3) | every backend image | built in | – |
| Node | 22 (Next.js 16.4.6, React 19.2.4) | ems-frontend image | built in | – |

Versions of every container image deployed are fixed by digest in each release manifest
([cd.md, The release manifest](cd.md#the-release-manifest)). The local and test stacks pin the
images listed in `docker-compose.yml`, `e2e/compose.yml` and `load-tests/compose.yml`.

## Backups: configured versus demonstrated

| Data | Configured | Demonstrated | Not demonstrated |
|---|---|---|---|
| PostgreSQL (all 10 databases) | continuous WAL archive + daily base backup to `s3://ems-postgres-backups/<env>/`; retention 7 / 14 / 30 days (dev / staging / production); RPO at most 5 min | 26 Dec 2026, kind + MinIO: base backup, WAL archiving with no failures, point-in-time restore into an isolated namespace (row before the target present, row after absent, `flyway_schema_history` identical in all 10 databases), 51 s to Ready ([postgres.md, Verification](postgres.md#verification)) | against the real object store and its IAM; with production-sized data; restore time at scale |
| Sealing keys | `keys.sh backup` to an offline store, by the operator | backup and restore-before-install on kind ([secrets.md, Verification](secrets.md#verification)) | the team's real offline store |
| RabbitMQ messages | quorum queues replicated across 3 nodes in staging and production, 1 in development; no backup | leader node force-killed with 300 queued messages: new leader in 2.0 s, nothing lost, on kind ([rabbitmq.md, Verification](rabbitmq.md#verification)) | real nodes; a lost volume loses unconsumed messages (producers' outbox rows are already marked sent) |
| Object storage (avatars, receipts, CVs, letters) | **none** | – | everything: no versioning, replication or backup is configured ([limitations.md](limitations.md#data-protection-gaps)) |
| Redis | **none** (by design; only sessions and counters) | – | – |

A backup that has never been restored is a hope. Before go-live, run the restore procedure once
against the real backup store and record the result here.

## Rotation schedule (suggested)

| Secret | When | Procedure |
|---|---|---|
| Token signing key | yearly, and at once on suspected leak | [secrets.md](secrets.md#rotating-the-signing-key) |
| Sealing key | yearly, after a leaked backup | [secrets.md](secrets.md#rotating-the-sealing-key) |
| Database, RabbitMQ, Redis, storage, SMTP, AI credentials | on staff change or suspected leak | [secrets.md, Rotating credentials](secrets.md#rotating-credentials) |
| Backup store key | with the storage provider's policy | re-seal `ems-postgres-backup-s3` |
