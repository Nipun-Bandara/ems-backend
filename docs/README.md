# EMS documentation

Start here. Everything below is in this repository; the frontend keeps its own setup, BFF and
browser-test documentation in [ems-frontend](https://github.com/Nipun-Bandara/ems-frontend).

## New to the project

1. [Getting started](getting-started.md): clone, run locally, and walk through sign-in and the leave demo.
2. [Architecture](architecture/README.md): services, data ownership, routes, the trust boundary, events.
3. [Flows](architecture/flows.md): e-mail verification, leave approval with compensation, letters;
   transactions, at-least-once delivery, idempotency and freshness.
4. [Decisions (ADRs)](adr/README.md) and [limitations and deferred work](limitations.md).

## Operating it

- [Operations handbook](operations.md): where every runbook is (restore, parked-message replay,
  rollback, rotation), the dependency inventory, and backups configured versus demonstrated.
- [Deployment](deployment.md), [continuous delivery](cd.md), [production release runbook](release-runbook.md).
- [PostgreSQL](postgres.md), [RabbitMQ](rabbitmq.md), [secrets and signing keys](secrets.md),
  [observability](observability.md), [resilience](resilience.md).
- [Performance and capacity](performance.md), measured with `load-tests/`.

## Building and testing it

- [Test matrix](test-matrix.md), [CI](ci.md), [testing](testing.md), [contracts](contracts.md).
- [Releases](releases/README.md).

## Per service

| Service | Document |
|---|---|
| identity | [identity.md](identity.md) |
| org | [teams.md](teams.md), [projects.md](projects.md) |
| employee | [employee-service.md](employee-service.md), [file-storage.md](file-storage.md) |
| leave | [leave.md](leave.md) |
| timesheet | [timesheets.md](timesheets.md) |
| claim | [claims.md](claims.md) |
| recruitment | [recruitment.md](recruitment.md) |
| engagement | [engagement.md](engagement.md), [dashboard.md](dashboard.md) |
| document | [documents.md](documents.md) |
| notification | [notifications.md](notifications.md) |

The per-service documents also record the evidence of the item that built them; where they and the
architecture pages disagree about the current state, the architecture pages were checked last
(v0.7.0).
