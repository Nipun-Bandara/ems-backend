# API and event contracts

EMS services talk to the frontend over HTTP and to each other over RabbitMQ events. This page
covers where those contracts live, what checks them, and how to change one without breaking a
consumer.

## Where the contracts live

| What | Where | Owner |
|---|---|---|
| Index of every contract | `contracts/manifest.json` | – |
| OpenAPI, one per public API | `identity-service/api/openapi.json`, `docs/openapi/employee-profile.json`, `leave-service/api/leave.openapi.json`, `timesheet-service/api/openapi.json`, `claim-service/api/openapi.json`, `recruitment-service/openapi.json`, `engagement-service/openapi.json`, `document-service/openapi.json`, `notification-service/openapi.json` | the service that serves it |
| Event schemas, versioned | `contracts/events/<type>/v<n>.schema.json` (JSON Schema 2020-12), plus the shared `envelope.v1` and `leave-request.v1` | the producing service |
| Event fixtures | `contracts/events/<type>/fixtures/v<n>-*.json` | the producing service |
| What each consumer reads | `contracts/consumers/<consumer>.json` | the consuming service or the frontend |

The OpenAPI files are written by hand and checked in. They are the source of truth: no running
server is needed to read them, and the frontend's types come from these files (see
[Frontend types](#frontend-types)). Generating them from code instead, with springdoc, would
make every annotation change a type change in the frontend. It would also need a booted service
to produce them.

Versioned event schemas cover the events consumed across service boundaries:

| Event | Producer | Consumers (what they read is in `contracts/consumers/`) |
|---|---|---|
| `leave.approved` v1 | leave-service `LeaveWorkflowService` | notification `InboxConsumer`, `LeaveNotificationConsumer`; engagement `DashboardProjector` |
| `leave.balance.restored` v1 (compensation) | leave-service `LeaveWorkflowService` | notification `InboxConsumer`; engagement `DashboardProjector` |
| `user.assignment.updated` v1 (profile assignment) | identity-service `UserServiceImpl`, `DepartmentProjectionHandler` | employee, leave, document, claim and timesheet projection handlers |
| `document.letter.issued` v1 (issued documents) | document-service `LetterIssueService` | notification `InboxConsumer` |

An event schema describes the whole `EventEnvelope` (`eventId`, `type`, `occurredAt`,
`correlationId`, `payload`) as it travels on the broker. It does not cover just the payload map.

## What checks them

### Contract catalogue (`ems-common` `ContractCatalogTest`, no Docker)

This runs in its own CI job on every PR. It checks that:

- the manifest lists every contract, and every listed file exists and parses;
- every fixture validates against its schema version, and later versions still accept earlier
  fixtures;
- every field in every `contracts/consumers/*.json` is **declared, required, and of the expected
  type**. The frontend's expectations are included. A schema change that drops or retypes a
  field someone reads fails here, and the failure names the consumer and the field;
- the schemas enforce this. For each consumed field, a copy of the minimal fixture without the
  field, and a copy with the field retyped, must be rejected. A copy with unknown fields added
  must be accepted.

### Provider verification (Testcontainers, in the build job)

Real requests go through the real controllers, security, and error handlers (MockMvc), backed by
a real Postgres. Each response must have a status the contract declares for that operation, and
a body that validates against the declared schema. `$ref`, `nullable` (3.0), type arrays (3.1),
formats, and enums are all enforced.

| Test | Covers |
|---|---|
| `identity-service` `IdentityContractTest` | register, login (unverified, bad password, malformed body), refresh rotation and reuse detection, `/me`, logout; user pagination (`hasNext`/`hasPrevious`), access errors, assignment; `user.assignment.updated` on the wire |
| `leave-service` `LeaveContractTest` | request reads, inbox, balances, approval (202), workflow; 400/401/403/404/409 errors; `leave.approved` and `leave.balance.restored` on the wire; producer enums vs schema enums; the assignment consumer |
| `document-service` `DocumentContractTest` | letter request, review, generation, PDF, issue, issued download; document and letter pagination; 400/401/403/404/409 errors; `document.letter.issued` on the wire; `LetterType` vs schema enum; the assignment consumer |

Events are checked on the wire. The test reads the outbox row exactly as `OutboxPoller` would
(`EventContract.fromOutbox`), serialises it with the service's own `MessageConverter`, and
validates those bytes. Hand-built maps are never validated.

### Consumer verification

Every fixture, minimal and additive, is turned into broker bytes. Those bytes are read back with
the converter and `EventEnvelope<JsonNode>` parameter type a `@RabbitListener` uses, then handed
to the real handler. Where the test has a database, the same bytes are delivered twice, and the
test checks that they are processed exactly once (`processed_event` holds one row, with one
effect).

| Test | Consumer |
|---|---|
| notification `NotificationConsumerContractTest` | `InboxConsumer` and `LeaveNotificationConsumer`, both with duplicates; unknown enum values |
| engagement `DashboardConsumerContractTest` | `DashboardProjector` mapping of the request snapshot |
| leave `LeaveContractTest`, document `DocumentContractTest` | assignment projection handlers, with duplicates |
| employee `AssignmentConsumerContractTest` | the record and Bean Validation step `EmployeeProfileHandler` runs before writing |

claim-service and timesheet-service consume `user.assignment.updated` too. They are covered by
their field-reliance fixtures in the catalogue, but have no runtime fixture test yet.

### Tooling and dependencies

- `com.networknt:json-schema-validator` 3.0.9, **test scope only**, version managed in the root
  pom. It validates both OpenAPI 3.0 and 3.1 schemas and JSON Schema 2020-12. It is built on
  Jackson 3 (`tools.jackson`), like Boot 4, and brings in only `itu` and `slf4j`. It was picked
  over Pact or Spring Cloud Contract because those need a broker or stub-generation pipeline and
  would duplicate the hand-written OpenAPI files this repo already has.
- `ems-common` publishes its `src/test` as a `test-jar` (`com.ems.common.contract`:
  `Contracts`, `OpenApiContract`, `EventContract`). Services depend on it in test scope. Nothing
  reaches a production classpath.

## Changing a contract

### Compatible changes (no version bump)

- **Add an optional field** to a response or event payload. Consumers ignore unknown fields:
  Jackson 3 does not fail on unknown properties, and every consumer reads the fields it needs
  from `JsonNode` or a record. The `v1-additive` fixtures pin this behaviour.
- **Add an operation or a response status** to an OpenAPI file.
- **Add an enum value that every consumer ignores or treats generically.** Check the consumers
  first. For example, `InboxConsumer` ignores `leave.balance.restored` outcomes other than
  `APPROVAL_FAILED`, so adding an outcome is compatible.

Steps:

1. Change the producer and its contract in the same PR. Add a fixture if the shape is new.
2. CI runs the catalogue, then the provider test, which fails if code and contract disagree.
3. In ems-frontend, run `npm run contracts:sync && npm run contracts:gen`, review the type diff,
   and commit it. Frontend CI's drift check fails until this is done.

### Breaking changes

A change is breaking if it removes or renames a field someone reads, changes a type, makes a
field nullable or optional, or adds an enum value that a consumer rejects. One example: a new
`letterType` is rejected by `InboxConsumer.letterLabel`, which is tested and rolled back.

The catalogue and provider tests are built to fail on these. Do not resolve that by editing the
consumer fixture. Migrate instead.

**Events:** use expand, then migrate, then contract.

1. Add `v<n+1>.schema.json` and `v<n+1>-*` fixtures, and add the version to the manifest. Keep
   `v<n>`.
2. Ship consumers that accept both versions, telling them apart by the presence of the new field,
   or by `type`. If the change is too big for that, use a new event type such as
   `leave.approved.v2`. Update `contracts/consumers/*.json` to the new version.
3. Switch the producer to `v<n+1>`. Its provider test now validates against the new schema.
4. Once nothing older than `v<n+1>` can still be in a queue, including retry and parked queues,
   remove `v<n>` from the manifest and delete its schema and fixtures.

**Adding an enum value that a consumer rejects:** release the consumer first, then the producer.
Until the consumer is released, the event fails and is retried or parked. It is never recorded
as processed, so it can be reprocessed once the consumer is fixed.

**HTTP:** add the new field or endpoint alongside the old one, move the frontend over (types
regenerate, and `tsc` points at every use), then remove the old one in a later release. Never
change a field's meaning under the same name.

## Frontend types

ems-frontend keeps a copy of each OpenAPI file in `contracts/openapi/` and generates
`app/types/contracts/<name>.d.ts` from it with `openapi-typescript`:

```bash
npm run contracts:sync    # copy from ../ems-backend (or $EMS_BACKEND_DIR), per contracts/manifest.json
npm run contracts:gen     # regenerate app/types/contracts/*.d.ts
npm run contracts:check   # fail on any drift (CI)
```

Frontend CI checks out this repository's contract files from `development` (the repository is
public) and runs `contracts:check --require-backend`. That fails if the copy differs from the
backend, or if the generated types differ from a fresh generation. A field the frontend relies
on that disappears from a contract fails twice: here in `ContractCatalogTest`, through
`contracts/consumers/ems-frontend.json`, and in the frontend's `tsc` after regeneration.

Merge order: a backend PR that adds or changes a contract merges first. The frontend's drift job
then asks for `contracts:sync`.
