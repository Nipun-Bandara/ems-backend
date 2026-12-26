# PostgreSQL on Kubernetes

How EMS runs PostgreSQL in a cluster: the operator, one database cluster per environment, a login
per service, migrations before each rollout, backups, isolated restores and failover. The
application overlays are covered in [deployment.md](deployment.md). This page covers the data
tier underneath them.

| Path | What it holds |
| --- | --- |
| `deploy/platform/postgres/operator/` | Pinned operator versions and checksums (`versions.env`) and `install.sh` |
| `deploy/platform/postgres/cluster/base/` | Cluster, per-service roles and databases, TLS, backups, network policies |
| `deploy/platform/postgres/cluster/overlays/<env>/` | Per-environment instances, sizes, database names, backup target, endpoints |
| `deploy/platform/postgres/restore/` | Template for an isolated point-in-time restore |
| `deploy/platform/postgres/validate.py` | Structural and `--deployable` checks of the overlays |
| `deploy/platform/postgres/verify/` | Disposable kind run of everything on this page (`verify.sh`) |
| `deploy/database/provision.sh` | Service credentials and CA trust per environment |
| `deploy/database/migrate.sh` | Pre-rollout migration gate (one Job per changed service) |
| `deploy/k8s/overlays/components/postgres/` | Application side: Flyway off in pods, CA mount, migration egress |

## Operators

| Component | Version | Why |
| --- | --- | --- |
| [CloudNativePG](https://cloudnative-pg.io) | 1.31.0 | Runs the PostgreSQL clusters: failover, replicas, roles, databases, TLS, backups. 1.31 supports Kubernetes 1.35–1.37 and PostgreSQL 15–19. |
| [Barman Cloud plugin](https://github.com/cloudnative-pg/plugin-barman-cloud) | v0.16.0 | WAL archiving and base backups to S3-compatible storage. Needs CloudNativePG ≥ 1.30. CloudNativePG's built-in `barmanObjectStore` is deprecated and removed in 1.32, so EMS starts on the plugin. |
| [cert-manager](https://cert-manager.io) | v1.22.0 | Required by the plugin (mTLS with the operator). Also issues each environment's PostgreSQL CA and server certificates. |
| PostgreSQL image | `ghcr.io/cloudnative-pg/postgresql:17.12-minimal-trixie`, pinned by digest | Same major version as local development (`postgres:17`). The minimal image is enough because the plugin's sidecar carries the backup tools. |

```bash
deploy/platform/postgres/operator/install.sh
```

The script downloads the three release manifests and refuses any whose sha256 differs from
`versions.env`. It then applies them server-side and waits for each operator. Re-running it is
safe: server-side apply converges and never deletes a CRD, a cluster or a volume.

To upgrade, change one component at a time. Read its release notes, update its URL and checksum
in `versions.env`, run `verify/verify.sh`, then re-run `install.sh`. CloudNativePG upgrades its
instance managers in place. Each PostgreSQL pod restarts once, replicas first, then a
switchover.

## Clusters and availability

Each environment has one `Cluster` named `ems-postgres` in its own namespace,
`ems-<environment>-postgres`. The namespace is separate from the application namespace so its
volumes, quota and network rules never change with an application rollout. Pods run under the
`restricted` Pod Security Standard.

| | development | staging | production |
| --- | --- | --- | --- |
| Instances | 1 | 2 (primary + async standby) | 3 (primary + 2 standbys, quorum sync `any 1`) |
| Anti-affinity | – | preferred, per node | required, per node |
| Storage | 5 Gi | 20 Gi | 100 Gi data + 50 Gi WAL volume |
| Requests / limits | 250m, 512 Mi / 1 Gi | 500m, 1 Gi / 2 Gi | 2 CPU, 4 Gi / 4 Gi (guaranteed) |
| Primary lost | Down until the pod and volume return, or a restore from backup | Automatic failover. Transactions not yet streamed can be lost (RPO > 0). | Automatic failover with no committed transaction lost (RPO 0) |
| Limits | No high availability. A node or volume loss means a restore from the last archived WAL. | Only one standby. While it is rebuilding there is no failover target. | With one standby down, writes continue. With both down, writes block (`dataDurability: required`) until one returns, which is deliberate. Needs ≥ 3 schedulable nodes. |

CloudNativePG also creates a PodDisruptionBudget for each cluster. Node drains move one
instance at a time, and the primary moves by switchover, not failover.

Clients always use the `ems-postgres-rw` Service, which follows the primary. Failover time is
the operator noticing the lost primary, plus promoting the standby, plus Hikari opening new
connections. Measured numbers are under [Verification](#verification).

## Databases, logins and access

Each service has one database, using its existing name (`identity_db`, `employee_db`, …).
Each overlay appends the environment suffix already used by the application overlays
(`EMS_DB_SUFFIX`: `_dev`, `_staging`, `_prod`), giving names like `identity_db_staging`. The
suffix is redundant with a cluster per environment, but a misrouted connection can then never
land in another environment's data.

Each service has two logins. Neither is a superuser, and neither can create databases or roles,
replicate or bypass row security:

| Login | Used by | Can do |
| --- | --- | --- |
| `<svc>_migrator` | The migration Job only | Owns `<svc>_db` and its `public` schema. Runs DDL. Connection limit 5. |
| `<svc>_app` | The service's pods | `CONNECT` on its own database. `USAGE` on the schema. `SELECT/INSERT/UPDATE/DELETE` on tables and `USAGE/SELECT/UPDATE` on sequences. Read-only on `flyway_schema_history`. Connection limit 40 (2 replicas × Hikari 10, plus surge). |

The local docker-compose pattern of one shared superuser `ems` owning every database is not used
in any cluster. The `postgres` superuser has no password and cannot log in over the network
(`enableSuperuserAccess: false`). The operator administers through the pod's local socket.

Isolation is enforced in four independent layers:

1. **pg_hba** (`cluster/base/cluster.yaml`). Every service login belongs to the group
   `ems_services`. The only rules that accept it are `hostssl /^<svc>_db(_[a-z]+)?$
   <svc>_app,<svc>_migrator`, followed by `host all +ems_services all reject`. A login is
   refused by every other database, including `postgres`, and by any non-TLS connection.
2. **Database privileges** (`Database` resources). `CONNECT`, `CREATE` and `TEMPORARY` are
   revoked from `PUBLIC`. `CONNECT` is granted to `<svc>_app` only. `CREATE` on the `public`
   schema is revoked from `PUBLIC`. `databaseReclaimPolicy: retain` means deleting the
   resource never drops the database.
3. **Network policies.** In the database namespace, default deny applies, and port 5432 accepts
   only pods labelled `domain-service` or `database-migration` from the same environment's
   application namespace. In the application namespace, `egress-postgres` reaches only that
   cluster. The operator, replication, DNS, the API server, the backup store and metrics each
   have their own narrow rule.
4. **TLS with host verification.** Services connect with `sslmode=verify-full` against the
   environment's own cert-manager CA. The CA is valid for ten years; server certificates
   rotate every 90 days and reload without a restart. The CA certificate (public part only) is
   mounted at `$HOME/.postgresql/root.crt`, where the JDBC driver looks by default, so
   `DB_URL` is unchanged.

Credentials are never in the repository. `deploy/database/provision.sh credentials <env>`
generates any missing password and stores it twice with the same value:

- as `ems-<svc>-{app,migrator}` in the database namespace, where CloudNativePG sets the role
  password;
- as `<svc>-service-db{,-migrator}` in the application namespace, where pods read it.

Passwords are never printed and never passed on a command line. Existing Secrets are never
changed. A platform with a secret manager can create the same Secrets itself instead.

### Rotation

Write the new password to both copies of the Secret in the same change. CloudNativePG re-applies
the role password within seconds, because the database-side Secret carries `cnpg.io/reload`.
Then restart the service's Deployment (`kubectl rollout restart`), since pods read the password
from an environment variable at start.

Sessions that are already open are not affected by the change. Until the restart, though, the
running pods hold the old password, and any new connection they open is refused. So restart
straight after updating the Secrets. A rolling restart keeps the service available, but expect
a short burst of connection errors in between.

## Order of first deployment

```bash
deploy/platform/postgres/operator/install.sh                      # once per Kubernetes cluster
kubectl apply -f deploy/platform/postgres/cluster/overlays/<env>/namespace.yaml
kubectl apply -f deploy/k8s/overlays/<env>/namespace.yaml
kubectl -n ems-<env>-postgres create secret generic ems-postgres-backup-s3 \
  --from-file=ACCESS_KEY_ID=… --from-file=ACCESS_SECRET_KEY=…    # supplied by the storage owner
deploy/database/provision.sh credentials <env>
kubectl apply -k deploy/platform/postgres/cluster/overlays/<env>
kubectl -n ems-<env>-postgres wait cluster/ems-postgres --for=condition=Ready --timeout=15m
deploy/database/provision.sh trust <env>
deploy/database/migrate.sh deploy/k8s/overlays/<env> && kubectl apply -k deploy/k8s/overlays/<env>
```

Before any of this, record the real API server endpoint and backup store address (replacing the
RFC 5737 placeholders). Then `deploy/platform/postgres/validate.py --deployable` must pass, as
`deploy/k8s/overlays/validate.py --deployable` must for the application.

### Existing data

Nothing here deletes or recreates a database or volume. Applying an overlay to an existing
cluster changes only what differs. Deleting a `Database` resource leaves the database in place.
Deleting the `Cluster` keeps its PersistentVolumeClaims only if the storage class retains them,
so never delete a Cluster to "re-apply the plan".

To bring data from the current shared server, use `pg_dump --no-owner --no-privileges` for each
database. Restore it into the new database as its `<svc>_migrator`, then run `migrate.sh --all`:
Flyway validates the history it finds, and the `afterMigrate` callback re-grants the runtime
login. Keep the source until the copy is verified.

## Migrations

Schema changes run **once per release, before the rollout**, never in the application pods.
Pods start with `SPRING_FLYWAY_ENABLED=false` (`components/postgres`). Their runtime login could
not run DDL anyway.

```bash
deploy/database/migrate.sh deploy/k8s/overlays/<env> && kubectl apply -k deploy/k8s/overlays/<env>
```

`migrate.sh` renders the release, compares each domain service's image with the live
Deployment, and for each service that changed (or each named service, or `--all`) creates one
Job:

- **Same image and migrations as the release.** The Job runs the release's own image, so the
  migrations are exactly those that will run in production. There is no separate migration
  artifact to drift.
- **Migrate-only start.** The Job sets `-Dspring.context.exit=onRefresh`,
  `spring.main.lazy-initialization=true` and `web-application-type=none`. Flyway runs during
  the context refresh, and nothing else is created eagerly: no web server, listeners,
  schedulers, broker, cache or storage clients, and no JWT keys. The JVM exits 0 once the
  refresh completes. A failed migration fails the refresh and the JVM exits 1. Each service
  takes 10–20 seconds.
- **One execution per database.** The Job name carries a hash of the image, and Jobs run with
  `backoffLimit: 0`, `parallelism: 1` and `completions: 1`. Re-running the same release skips
  Jobs that already completed. A failed Job is never retried; the fix is a new release, and so
  a new Job. Flyway's PostgreSQL advisory lock serialises anything that still reaches the same
  database concurrently. Services migrate in parallel, `MIGRATE_PARALLELISM` at a time
  (default 3), because their databases are independent.
- **Least privilege.** The Job connects as `<svc>_migrator`, with the release's database
  settings inlined from the render (the release's ConfigMaps do not exist yet). After a
  successful migration, the `afterMigrate.sql` callback (`deploy/database/flyway-callbacks/`)
  grants `<svc>_app` data access to every table and sequence that now exists. This includes
  tables the release just created, so the new pods start with exactly the privileges they need.
- **Rollout gate.** `migrate.sh` exits non-zero on any failure or timeout and prints
  `ROLLOUT BLOCKED` with the failing statement. The pipeline then never applies the overlay, so
  the running Deployments, which are the previous release, are untouched. PostgreSQL DDL is
  transactional, so a migration that fails half-way leaves no partial change and no history
  row.

### Rolling releases: expand, then contract

During a rolling update, old and new pods run against the same schema at the same time. After a
rollback, the old release runs against the newer schema. Every migration must therefore be
compatible with the release before it:

1. **Expand** (release N): add nullable columns, new tables, new indexes (`CONCURRENTLY` in a
   non-transactional migration for large tables), and write both old and new shapes. Never
   rename or drop anything the previous release reads.
2. **Migrate data** in the application or a later migration, in batches.
3. **Contract** (release N+1 or later, once N is the oldest release that could still be running
   or rolled back to): drop the old columns or tables and tighten constraints.

**Rolling back the application does not roll back the schema.** Flyway runs forward only. Redeploying
the previous image leaves every migration in place, which is why each migration must be
backward-compatible. To undo a migration, write a new forward migration. Restoring a backup
is for data loss, not for schema rollback, because it also discards every write since the
target time.

## Backups

Each cluster archives WAL continuously and takes a base backup daily at 01:00 UTC, plus one
immediately when it is created. Both go through the Barman Cloud plugin to
`s3://ems-postgres-backups/<environment>/ems-postgres/`, gzip-compressed.

| | development | staging | production |
| --- | --- | --- | --- |
| Retention (base backups and the WAL they need) | 7 days | 14 days | 30 days |
| Recovery point | Last archived WAL segment: at most `archive_timeout` (5 min) behind, usually seconds | same | same |

The object-store endpoint and bucket are per environment, set in the overlay. The access key is
**not**: the storage owner creates Secret `ems-postgres-backup-s3` (keys `ACCESS_KEY_ID`,
`ACCESS_SECRET_KEY`) in the database namespace. Give it write access to that environment's
prefix only. Give restore exercises a separate read-only key. For a private CA on the endpoint,
add `endpointCA` to the ObjectStore.

To check backups: `kubectl -n ems-<env>-postgres get backups`, the ObjectStore status, and
`pg_stat_archiver` (`failed_count` must stay 0). Alert on a failed archive or on a missing daily
backup.

## Restore

The restore always goes into **an isolated, new cluster**. The source cluster keeps running and
is never overwritten.

1. Copy `deploy/platform/postgres/restore/` (or layer an overlay on it). Set the namespace, the
   source's `destinationPath` and `endpointURL`, the storage size, and `recoveryTarget.targetTime`
   (RFC 3339, UTC). Set the API server and object-store addresses in its network policies.
2. Create Secret `ems-postgres-backup-s3`, preferably read-only, in the restore namespace.
3. Run `kubectl apply -k <restore-dir>` and wait for `cluster/ems-postgres-restore` to become
   Ready.
4. Inspect with `kubectl exec ems-postgres-restore-1 -c postgres -- psql -d <db>`. Check the
   representative records around the target time and `flyway_schema_history`.

What makes the copy isolated:

- It has no WAL archiver, so it can never write into the source's backup path.
- Its namespace admits no client at all, only the operator.
- No application points at it.

Using a restored copy to replace a broken environment is a separate decision. Stop the
application, take a final backup of the broken cluster, and repoint `POSTGRES_HOST` (or
bootstrap a new `ems-postgres` from the same backups). Never delete the broken cluster's
volumes until the replacement is verified.

## Verification

```bash
deploy/platform/postgres/verify/verify.sh        # KEEP=1 to leave the kind cluster up
```

This creates a disposable kind cluster `ems-postgres`, using its own kubeconfig in
`verify/.work`; the user's kubeconfig is untouched. It installs the pinned operators from
checksum-verified manifests and server-side dry-runs all three environments. It then runs the
**staging** overlay as committed. Only the volume sizes, the memory, the backup endpoint (a
throwaway MinIO) and the API server address change. Then it checks:

- **Access.** All 20 logins have the expected attributes. 10 out of 10 runtime logins connect
  to their own database over verify-full TLS. 10 out of 10 are refused by another service's
  database and by `postgres`. None can create tables, create databases or drop another
  database. Migrators cannot reach other databases either. Plaintext connections are refused.
  A gateway pod, a pod from another environment and any pod trying the restored copy cannot
  open a TCP connection.
- **Migrations.** `migrate.sh` runs 10 Jobs, one per database. Each table is owned by its
  migrator. A re-run migrates nothing. Pods start without Flyway and serve reads and writes
  under their `*_app` logins.
- **Blocked rollout.** A release whose identity migration fails half-way exits with
  `ROLLOUT BLOCKED`, and `kubectl apply` never runs. The old pod keeps serving writes. The
  schema history and the table are unchanged, because the partial statement was rolled back.
- **Backup and restore.** A base backup completes and WAL archives with no failures. Marker rows
  are written either side of a target time, then restored into an isolated namespace. The row
  before the target is present and the one after is absent. `flyway_schema_history` is
  identical to the source in all 10 databases. Nothing is written to the backup store.
- **Failover.** The primary is force-killed while a client writes through identity's API and
  a client holds read-write sessions. The run reports promotion time, when the cluster returns
  to 2 out of 2 instances, and when each client recovers.

Measured on a laptop kind cluster (single node, so anti-affinity is only "preferred"):

| Measurement (run of 26 Dec 2026, 57 checks passed) | Result |
| --- | --- |
| Staging cluster bootstrap (2 instances, images cached) | 33 s to Ready |
| 10 migration Jobs, 2 at a time | 81 s |
| Isolated point-in-time restore (small data set) | 51 s to Ready |
| Primary killed without grace → standby promoted and ready | 24.4 s |
| → read-write session through `ems-postgres-rw` succeeds again | 26.1 s |
| → identity API writes succeed again (Hikari reconnect; requests hung, then timed out, in between) | 28.9 s |
| → old primary rejoined as standby (2/2 instances) | 36.4 s |
| Write acknowledged before the kill | Survived (low write rate; async standby gives no guarantee) |

On staging, plan for about 30 seconds of write unavailability when the primary fails, and
seconds of possible data loss. Production's synchronous standby removes the loss but not the
pause.

### Not exercised locally

- **Real object storage and its IAM.** MinIO stands in for the backup store. Restricting a key
  to one prefix, and read-only restore keys, must be checked against the real provider.
- **Production topology.** This means 3 instances on 3 nodes, quorum synchronous replication,
  and the write block when both standbys are down. A single-node kind cluster cannot schedule
  `required` anti-affinity. The production overlay is validated structurally and by server
  dry-run only.
- **Volume snapshots, storage classes and disk-full behaviour.** These depend on the platform's
  CSI driver.
- **API server address.** The real environments need their API server endpoint in
  `egress-kubernetes-api`. On managed clusters it can change, so check it after control-plane
  upgrades.
