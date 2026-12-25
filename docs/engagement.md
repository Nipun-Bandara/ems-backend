# Engagement — item 39 foundation (contracts for items 40–41)

## PR description and compatibility

Item 39 adds **engagement-service** on port **8089**. It has its own **engagement_db**,
the work queue **engagement.q**, and the gateway prefix `/api/engagement/**`. Branch
`feat/engagement-service` was cut from development `94b3a51` (items 26 and 38 merged).
It copies the recruitment foundation from item 36: identity comes from the common
`GatewayAuthenticationFilter`, errors use `BaseExceptionHandler`, migrations use
`OutboxSchemaMigration`, and messaging uses the transactional `OutboxPublisher` and
`QueueFactory`. There are no domain tables, consumers or storage yet. Items 40
(shared events) and 41 (personal goals and todos) build on the contracts below.
Chat, comments, reactions, social feeds, followers and free-form broadcasts are out
of scope and must not be added under this service.

**Dependencies.** All versions come from the parent: ems-common; the Spring Boot
starters for web MVC, JSON, security, data JPA, AMQP, actuator and Flyway; Flyway's
PostgreSQL module and the PostgreSQL driver. Tests use the web MVC test starter and
the Testcontainers PostgreSQL, RabbitMQ and JUnit modules. Nothing new is added to
the parent and nothing changes in ems-common. Validation and AspectJ (for
`@IdempotentConsumer`) are left for items 40–41, which will need them.

**Compatibility.**
- The changes are additive: a new module in the root `pom.xml`, a gateway route
  `engagement-service` in the development, staging and production profiles, and
  `ENGAGEMENT_SERVICE_URL` (default `http://localhost:8089`) in `api-gateway/.env.example`.
- No existing route, schema or message changes.
- `db/init.sql` already creates `engagement_db` on a fresh stack. An existing
  PostgreSQL volume needs an operator to create that database. Nothing here resets
  volumes or touches other databases.
- Docker Compose, CI and deployment manifests are outside this task's allowed files,
  so the service is not yet added to Compose or deployment.

## API and security boundary

| Method/path | Permission | Result |
| --- | --- | --- |
| GET `/api/engagement/ping` | Any authenticated gateway identity | 200 `{"service":"engagement-service","status":"ok","userId":"42"}` |
| GET `/api/engagement/admin/ping` | HR_MANAGER or SYSTEM_ADMIN | Same response |
| GET `/api/engagement/settings` | Any authenticated identity | 200 `{"timezone":"Asia/Colombo","serverTime":"2026-12-25T06:30:00.123Z"}` |
| GET `/actuator/health` | Health probe | Actuator health |

- Anonymous requests get 401. Other roles get 403 on `/api/engagement/admin/**`, in
  the common error format.
- The gateway verifies RS256 tokens and replaces any client-sent identity headers.
- The service must be reachable only on the private network. `X-User-*` headers
  sent to it directly are trusted traffic, not a public authentication mechanism.

### Permissions (enforced now, at the URL level)

| Resource | Read | Write |
| --- | --- | --- |
| Shared events `/api/engagement/events/**` | Any authenticated user. Item 40 decides whether drafts are hidden from employees | **HR_MANAGER, SYSTEM_ADMIN only** (POST, PUT, PATCH, DELETE) |
| Administration `/api/engagement/admin/**` | HR_MANAGER, SYSTEM_ADMIN | HR_MANAGER, SYSTEM_ADMIN |
| Goals `/api/engagement/me/goals/**`, todos `/api/engagement/me/todos/**` | Owner only | Owner only |

- **Event writes are refused before routing.** Employees, department heads and
  finance managers get 403 on any write under `/events` even before item 40 adds the
  handlers, and even with a malformed body, so a missing handler can never open a
  write path.
- **Goals and todos are private.** The owner is always the gateway `userId`, stored
  immutably on the row. A request can never name an owner (no `userId` in the path or
  body), and another user's id returns 404, never 403. HR, admins and managers get no
  route to someone else's goals or todos. Adding one would be a separate, explicit
  requirement.
- **Item 41 must add per-row ownership checks.** The URL rules only require
  authentication on `/me/**`.

## Time contract (items 40–41)

**Timed values are UTC instants.** Event `startsAt` and `endsAt` are stored as
`timestamptz` and returned in ISO-8601 UTC with millisecond precision, e.g.
`2026-12-25T04:30:00.000Z`. Input must carry an offset (`Z` or `+05:30`); it is
normalised to UTC. A local date-time without an offset is rejected with 400, never
guessed. `endsAt` must be after `startsAt`.

**Date-only values belong to the configured zone.** All-day events use `startDate`
and `endDate` (inclusive), and goals and todos use `dueDate`, all as `YYYY-MM-DD`.
They are interpreted in `ENGAGEMENT_TIMEZONE` (IANA ID, default `Asia/Colombo`) and are
never turned into instants. "Today", "overdue" and "upcoming" are evaluated in that
zone. An event is either timed or all-day, never both.

**Display.** Clients read `GET /settings` and format instants in `timezone`, not the
browser's zone, so everyone sees the same company time. `serverTime` lets them detect
clock skew. The zone is validated at startup, and an unknown ID fails to start. DST
rules come from the JDK's time-zone data.

**Range queries.** `from` and `to` are UTC instants for a half-open window
`[from, to)` and match any event that overlaps it. The window must be at most 366
days, otherwise 400. To get a calendar day or month in the configured zone, clients
convert its local bounds to instants. All-day events overlap a window when their
dates, taken in the configured zone, intersect it.

**Event messages.** Item 40 may publish `engagement.event-published`,
`engagement.event-updated` and `engagement.event-cancelled` through the outbox, with
`eventId`, `title`, `version`, `startsAt`/`endsAt` (UTC) or `startDate`/`endDate`, and
`timezone`. Descriptions, attendee lists and personal data are left out. Goals and
todos are private and publish no events unless a later requirement (such as
reminders) defines a payload without their content.

## Pagination contract (items 40–41)

These are the same rules as recruitment.

| Parameter | Rule |
| --- | --- |
| `page` | 0-based integer, default 0, must be ≥ 0 |
| `limit` | 1–100, default 20 |
| Response | `{ "items": [...], "hasNext": bool, "hasPrevious": bool }` |

- Invalid values return 400.
- Results are filtered in SQL, by permission and owner, **before** paging. Nothing is
  fetched broadly and filtered afterwards.
- Every ordering ends with `id`, so pages are stable:
  - Events: `startsAt`, or `startDate` at midnight in the configured zone, then `id`.
  - Goals: `dueDate`, with no due date last, then `createdAt`, then `id`.
  - Todos: open before done, then `dueDate` with no due date last, then `createdAt`,
    then `id`.
- Every update carries a `version`. A stale version returns 409.

## Messaging

`MessagingConfig` declares `engagement.q`, `engagement.retry` and `engagement.parked`
through `QueueFactory`, with no domain bindings yet, as org-service does. Items 40–41
add their routing patterns and an `@IdempotentConsumer` listener there. Retries,
parking after `RabbitTopologyConfig.MAX_ATTEMPTS`, correlation IDs and the outbox
poller's backoff all come from ems-common, and `ems.messaging.enabled=false` turns
messaging off.

## Local setup and verification

Use the installed JDK 21 and Maven. Create `engagement-service/.env.development` from
`.env.example` with local PostgreSQL and RabbitMQ credentials. Never commit it. From
the backend root, run
`java -jar engagement-service/target/engagement-service-0.0.1-SNAPSHOT.jar`.

Focused verification: `mvn -B -pl ems-common,api-gateway,engagement-service -am verify`.
Build the gateway in the same reactor because the engagement tests launch its JAR.
Where Testcontainers cannot pull its Ryuk image, set `TESTCONTAINERS_RYUK_DISABLED=true`.
The tests use only disposable containers, never shared databases or brokers:

- **`EngagementIntegrationTest`:**
  - An empty PostgreSQL 17 migrates, and the common outbox tables exist.
  - 401/403/200 policy for ping and admin ping.
  - 403 for employees, department heads and finance managers on every event write
    method; 401 when anonymous; 404 for HR (no handler yet). Reads and `/me` routes
    are not HR-only.
  - The settings endpoint and the UTC format of instants; an invalid zone fails fast.
  - The packaged gateway in all three profiles, with real RS256 verification:
    authenticated ping 200, spoofed or anonymous 401, invalid token 401, employee
    token on admin ping 403.
- **`EngagementMessagingIntegrationTest`** (real PostgreSQL and RabbitMQ):
  - The topology is declared.
  - A committed outbox event is delivered with its correlation id; a rolled-back one
    never is.
  - **Broker outage:** with `rabbitmqctl stop_app`, the event stays unsent while
    `attempts` grows; after `start_app` it is delivered.
  - Messages on `engagement.retry` return to `engagement.q`; other services' retry
    keys do not reach it.
- **`MessagingConfigTest`:** queue names and bindings.

## Executed evidence — 25 December 2026 (Asia/Colombo)

- Focused: `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,engagement-service -am verify`
  passed. ems-common ran 15 (1 skipped), api-gateway 1, and engagement-service 11:
  - `EngagementIntegrationTest`: 6.
  - `EngagementMessagingIntegrationTest`: 4. During the outage test the poller logged
    "Could not publish outbox event" three times, then delivered the event.
  - `MessagingConfigTest`: 1.
  - The gateway probe reported, for development, staging and production:
    "authenticated 200, anonymous/spoofed 401, invalid token 401, correlation preserved".
- Root (baseline): `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -fae verify` passed for all
  12 reactor modules, from ems-common to engagement-service. Skips are only the
  existing opt-in tests (browser fixtures and the storage test).
- Ryuk was disabled only because this host cannot reach Docker Hub to pull its image.
  The test containers were removed when the tests finished.
- Not exercised:
  - A Compose or deployed instance against a real `engagement_db`; Compose
    provisioning is outside this task's allowed files.
  - Real identity-issued tokens: the probe signs its own RS256 tokens and serves them
    from a local JWKS.
  - Consumers on `engagement.q`, which arrive with items 40–41.
