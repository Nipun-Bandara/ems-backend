# 0001. One service per business capability, each with its own database

- Status: Accepted
- Date: identity, org, employee and the gateway before item 27; then leave (27), timesheet (31), claim (34), recruitment (36), engagement (39), document (44)

## Context

EMS covers identity, organisation, employee profiles, leave, timesheets, claims, recruitment,
engagement, documents and notifications. These change at different speeds, have different owners
(HR, managers, administrators) and different data sensitivity (credentials, CVs, salaries in
letters). The project is also a teaching vehicle for distributed-systems practice.

## Decision

- Ten domain services, one per capability above, plus an API gateway. Boundaries follow ownership
  of data and decisions, not technical layers: the service that decides something owns the rows
  that record it ([architecture](../architecture/README.md#services-and-data-ownership)).
- One PostgreSQL database per service, reachable only with that service's own logins. No service
  reads another's database. Cross-service data is a local projection built from events.
- No synchronous service-to-service calls. A service that needs to act on another's change
  consumes its event.
- Shared code lives in `ems-common` (security filter, error format, outbox, storage, messaging
  topology, observability) and carries no domain model.

## Consequences

- A service can be deployed, scaled, migrated and restored on its own, and an outage of one
  (for example claims) does not take down another (leave).
- Projections are eventually consistent. Every consumer has to handle late, duplicated and
  out-of-order events, and the UI has to tolerate a projection that is not there yet
  ([flows](../architecture/flows.md#read-model-freshness)).
- A new consumer cannot see events published before its queue existed; existing data reaches it
  by replay or reconciliation (leave's admin reconciliation, the dashboard rebuild, the
  `user.verified` snapshot replay described in [leave.md](../leave.md)).
- Twelve deployables and ten databases cost more to run than one application. At 25 concurrent
  users the services are nearly idle ([performance.md](../performance.md)); the split is for
  ownership and isolation, not load.

## Alternatives considered

- **A modular monolith** with one database and schemas per module. Cheaper to run and simpler to
  keep consistent; rejected because module boundaries would not be enforced at runtime, and the
  project's aim includes independently deployable services.
- **Synchronous calls between services** for cross-service reads. Simpler to read, but couples
  availability (a slow employee-service would slow leave) and invites distributed transactions.
