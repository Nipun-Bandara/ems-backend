# Testing

| Level | Where | Runs |
| --- | --- | --- |
| Unit and slice tests | `*/src/test` | `mvn verify`, every PR (`build` job) |
| Integration (Testcontainers) | `*IntegrationTest`, provider/consumer contract tests | same |
| Contract catalogue | `ems-common` `ContractCatalogTest` | every PR (`contracts` job); see `docs/contracts.md` |
| Browser end-to-end | ems-frontend `e2e/` (Playwright) | every PR (`e2e` job): `@smoke` into development, full suite into staging and main |

## Browser end-to-end fixtures in this repository

The Playwright suite, its runner and the seed live in ems-frontend; see that repository's
`docs/testing.md` for how to run it. This repository holds the backend fixtures it starts:

- `e2e/compose.yml`: a disposable `ems-e2e` compose project (Postgres, RabbitMQ, Redis, MinIO,
  MailHog) with its own container names, 127.0.0.1-bound ports in the 5xxxx range, and tmpfs
  instead of volumes. It never shares anything with `docker-compose.yml`.
- `e2e/db/init.sql`: the per-service databases plus `ems_e2e_guard`. The reset tooling refuses
  to touch a server that does not have the guard database.
- `leave-service/src/test/java/.../e2e/E2eLeaveServer.java`: starts the real leave-service and adds
  a loopback-only listener, `POST /faults/calendar/{requestId}`, that arms
  `WorkflowFaults.failCalendar` so the suite can force an approval to fail and check the
  compensation. It is in test sources (never packaged). It refuses to start without
  `EMS_E2E=true` or against any datasource other than the e2e Postgres. `WorkflowFaults` itself stays
  inert outside the test and development profiles.

Everything else runs from the packaged service jars with the `development` profile and
environment variables pointing at the e2e infrastructure. The e2e stack never reads a
developer's `.env.development` file.

```bash
# from ems-frontend, with this checkout at ../ems-backend (or EMS_BACKEND_DIR)
npm run e2e:build && npm run e2e:up && npm run e2e:smoke
npm run e2e:down
```
