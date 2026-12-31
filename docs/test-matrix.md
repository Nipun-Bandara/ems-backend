# Test matrix

What is tested, where it runs, and where its evidence is. "PR" means it runs on every pull request
into `development`; "release" means it gates promotion to staging or production.

## Automated, in CI

| Layer | What | Repository and command | When | Detail |
|---|---|---|---|---|
| Unit and integration | every backend module, with real PostgreSQL, RabbitMQ, Redis and MinIO in Testcontainers | ems-backend `mvn -B clean verify` (changed modules and their dependents) | PR | [ci.md](ci.md), [testing.md](testing.md) |
| Format | Spotless | part of `mvn verify` | PR | [ci.md](ci.md) |
| Event contracts | every schema, fixture and consumer expectation, including the frontend's | ems-backend `ContractCatalogTest` (job *Contract catalogue*, no Docker) | PR | [contracts.md](contracts.md#what-checks-them) |
| API provider contracts | responses of real controllers validate against the checked-in OpenAPI | `*ContractTest` per service, inside `mvn verify` | PR | [contracts.md](contracts.md#provider-verification-testcontainers-in-the-build-job) |
| Frontend type drift | vendored OpenAPI and generated types match the backend | ems-frontend `npm run contracts:check` | PR | ems-frontend `README.md` |
| Frontend static | ESLint, `tsc`, `next build` | ems-frontend `npm run lint`, typecheck, `npm run build` | PR | ems-frontend `docs/ci.md` |
| Browser end to end | the real frontend against the real services on a disposable stack: `@smoke` on PRs into development, the full suite on PRs into staging and main | ems-frontend `npm run e2e:smoke` / `e2e:full` (job *End-to-end* in both repositories) | PR / release | ems-frontend `docs/testing.md`, [testing.md](testing.md) |
| Secrets | gitleaks over the full history; the secret catalogue; no plaintext Secret | job *Secret scan* | PR | [secrets.md, Secret scanning](secrets.md#secret-scanning) |
| Images | build, Trivy scan against a reviewed baseline, digest per image | workflow *Release* on development | merge | [cd.md](cd.md) |
| Release gates | tag content, candidate, approvals, manifest identity | offline tests of the workflows' step scripts against a GitHub API stub | PR | [release-runbook.md](release-runbook.md) |

## Rehearsals and measurements (run by hand, evidence committed)

| What | Command | Last run | Evidence |
|---|---|---|---|
| Kubernetes overlays in a kind cluster | `deploy/k8s/overlays/verify/verify.sh` | see doc | [deployment.md, Verifying in a disposable cluster](deployment.md#verifying-in-a-disposable-cluster) |
| PostgreSQL: access, migrations, blocked rollout, **backup and point-in-time restore**, failover | `deploy/platform/postgres/verify/verify.sh` | 26 Dec 2026, 57 checks | [postgres.md, Verification](postgres.md#verification) |
| RabbitMQ: topology, logins, node loss, **parked-message replay** | `deploy/platform/rabbitmq/verify/verify.sh` | 81 checks | [rabbitmq.md, Verification](rabbitmq.md#verification) |
| Sealed secrets: sealing, key backup and restore, rotation | `deploy/platform/sealed-secrets/verify/verify.sh` | see doc | [secrets.md, Verification](secrets.md#verification) |
| **Release, deploy, failed rollout and rollback** (staging and production flow, two releases, browser checks during rollouts) | `deploy/release/verify/production.sh` | 31 Dec 2026, 43 checks | [release-runbook.md, Rehearsal](release-runbook.md#8-rehearsal) |
| Observability: traces across messaging, alerts firing and resolving | `docker compose -f docker-compose.observability.yml …` | see doc | [observability.md, Verification](observability.md#verification) |
| Resilience: timeouts, bulkheads, breakers | focused tests listed in the doc | see doc | [resilience.md](resilience.md) |
| **Load and failure limits** | `load-tests/run.sh` | 31 Dec 2026, two sessions | [performance.md](performance.md#results), reports [before tuning](../load-tests/results/20261231T043152Z/report.md) and [reference](../load-tests/results/20261231T045918Z/report.md) |
| Clone-to-local walkthrough | [getting-started.md](getting-started.md) | v0.7.0 | [releases/v0.7.0.md](releases/v0.7.0.md) |

## Not tested anywhere

See [limitations.md, Not yet exercised outside a laptop](limitations.md#not-yet-exercised-outside-a-laptop):
real GKE and Workload Identity, GHCR, GitHub environment approvals, restore against real object
storage, capacity beyond 25 users, and the BFF's `X-Forwarded-For` behaviour behind a real load
balancer.
