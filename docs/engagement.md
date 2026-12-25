# Engagement — item 39 foundation, item 40 events, item 41 goals and todos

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
| Shared events `/api/engagement/events/**` | Any authenticated user (there are no drafts) | **HR_MANAGER, SYSTEM_ADMIN only** (POST, PUT, PATCH, DELETE), except each user's own RSVP |
| Own RSVP `POST`/`DELETE /api/engagement/events/{id}/rsvp` | The caller's own answer | Any authenticated user, for themselves only |
| Administration `/api/engagement/admin/**` | HR_MANAGER, SYSTEM_ADMIN | HR_MANAGER, SYSTEM_ADMIN |
| Goals `/api/engagement/goals/**`, todos `/api/engagement/todos/**`, `/api/engagement/imports` | Owner only | Owner only |

- **Event writes are refused before routing.** Employees, department heads and
  finance managers get 403 on any write under `/events`, even with a malformed body,
  so a missing handler can never open a write path. The one exception is
  `/events/*/rsvp` (POST and DELETE), where the user is always the caller's gateway id.
  Controllers repeat the HR rule with `@PreAuthorize`.
- **Goals and todos are private.** The owner is always the gateway `userId`, stored
  immutably on the row. A request can never name an owner (no `userId` in the path or
  body), and another user's id returns 404, never 403. HR, admins and managers get no
  route to someone else's goals or todos. Adding one would be a separate, explicit
  requirement.
- **Per-row ownership (item 41).** The URL rules only require authentication; every
  goal and todo query filters on the owner, and links are checked in the service and by
  a composite foreign key. Item 41 moved the planned `/me/goals` and `/me/todos` paths
  to `/goals` and `/todos`, as its spec requires; nothing had been published under `/me`.

## Time contract (items 40–41)

**Timed values are UTC instants.** Event `startsAt` and `endsAt` are stored as
`timestamptz` and returned in ISO-8601 UTC with millisecond precision, e.g.
`2026-12-25T04:30:00.000Z`. Input must carry an offset (`Z` or `+05:30`); it is
normalised to UTC. A local date-time without an offset is rejected with 400, never
guessed. `endsAt` must be after `startsAt`.

**Date-only values belong to the configured zone.** All-day events use `startDate`
and `endDate` (inclusive), goals use `targetDate` and todos `dueDate`, all as `YYYY-MM-DD`.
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

**Event messages.** These are defined in the item 40 section below. They replace the
`engagement.event-*` names reserved here earlier. Goals and todos publish only a few
lifecycle events with ids and no content; see the item 41 section.

Item 40 events are always timed. All-day dates stay part of the contract for later
use, but item 40 does not implement them.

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
  - Goals: status (ACTIVE, COMPLETED, ARCHIVED), then `targetDate` with no date last,
    then `createdAt`, then `id`.
  - Todos: open before done, then `dueDate` with no due date last, then `createdAt`,
    then `id`.
- Every update carries a `version`. A stale version returns 409.

## Item 40: company events and RSVP (implemented)

Branch `feat/events`. The contract is in `engagement-service/openapi.json`.

| API (under `/api/engagement`) | Access | Behaviour |
| --- | --- | --- |
| GET `/events` | Any authenticated user | `upcoming` (default true: not yet ended), or `from`+`to` (overlap `[from,to)`, ≤ 366 days), `status`, `page`, `limit` (1–100, default 20); ordered by `startsAt`, `id` |
| GET `/events/{id}` | Any authenticated user | Detail with `attending`, `remaining` (null when uncapped), the caller's own `myRsvp`, `rsvpOpen` |
| POST `/events` | HR_MANAGER, SYSTEM_ADMIN | 201. `{title, description?, startsAt, endsAt, location, capacity?, organizer}` |
| PUT `/events/{id}` | HR_MANAGER, SYSTEM_ADMIN | `{version, ...}`; only before the event starts; capacity can't go below `attending` (409) |
| POST `/events/{id}/cancel` | HR_MANAGER, SYSTEM_ADMIN | `{version, reason}`; final; refused once the event has ended |
| GET, POST, DELETE `/events/{id}/rsvp` | The caller, for themselves | Read, attend or withdraw your own RSVP. Repeating an attend or a withdraw changes nothing and returns 200 with the current state |
| GET `/admin/events/{id}/attendees` | HR_MANAGER, SYSTEM_ADMIN | User ids of the people going, paginated |
| GET `/admin/events/{id}/history` | HR_MANAGER, SYSTEM_ADMIN | Creation, edits and cancellation with actor and reason |

**States.** `PUBLISHED → CANCELLED`, with no drafts and no deletion. Cancellation
records who, when and the reason, both on the event and as an `event_history` row.
`event_history` stores a snapshot after every change, so earlier versions stay readable.

**Schedule rules.** `endsAt` must be after `startsAt`, an event lasts at most 14 days,
it starts in the future, and at most two years ahead. Times are rounded to the
millisecond.

**RSVP and capacity.**
- `event_rsvp` has primary key `(event_id, user_id)`, so a retry updates the same row
  and never adds one. A withdrawal sets `WITHDRAWN`, which keeps the record.
- Each RSVP change locks the event row (`FOR UPDATE`) before checking capacity and
  updating the `attending` counter. When two people request the last place at once,
  one gets 200 and the other gets 409 "This event is full".
- A CHECK constraint (`attending <= capacity`) backs this up in the database.
- Cancelled events refuse RSVPs and withdrawals (409), and so do events that have
  started. A cancelled event's RSVPs stay frozen as they were.

**What employees see.** Counts and remaining places, plus their own answer only.
Attendee identities are visible only on the HR attendee route.

**Messages (through the outbox).**
- **Event changes:** `event.created`, `event.updated` and `event.cancelled` carry
  `eventId, title, startsAt, endsAt (UTC), location, capacity, status, version,
  timezone`, plus `reason` when cancelled. There is no description and no attendee
  data.
- **RSVPs:** `event.rsvp-confirmed` and `event.rsvp-withdrawn` carry
  `eventId, userId, status, attending, capacity`. They concern only the user who
  answered, and are emitted only when the answer actually changes.
- **Cancellation notices:** in the same transaction as the cancellation, each person
  still going gets their own `event.cancellation-notice` (the public event fields plus
  `recipientUserId`). No single message carries the attendee list.

**Notifications.** notification-service (`V10__event_notification.sql`) binds
`notification.engagement.q` to `event.cancellation-notice` and `user.verified`.
- It stores one delivery per event and recipient (`UNIQUE(company_event_id,
  recipient_user_id)`, so duplicate messages are harmless).
- It renders the schedule in the event's zone, e.g. "Thu 31 Dec 2026, 18:00–21:00
  (Asia/Colombo, GMT+05:30)".
- It sends the `event.cancelled` template with backoff and a stable Message-ID.
- Its contact snapshot is seeded from the existing claim contacts.
- Delivery is asynchronous: the email goes out after the outbox, the broker and the
  delivery poller have each run.

**Frontend.** The `/events` page shows:
- Upcoming cards, a date-range filter (calendar days in the company zone) and a
  status filter.
- A detail view with remaining places from server state, and RSVP or withdraw.
- For HR: create and edit (times entered in the company zone), cancel with a reason,
  and the attendee list.

The page asks the service (`/admin/ping`) on the server before rendering HR
controls, and the service enforces the same rule on every call. All times are shown
with the zone and its offset, for example "Asia/Colombo (GMT+5:30)".

**Dependencies and compatibility.**
- Adds the parent-managed `spring-boot-starter-validation` to engagement-service.
- Migrations V2 (engagement) and V10 (notification) only add tables. Existing routes
  are unchanged.
- An unsupported method now returns 405 instead of 500.
- The new event routes are under the existing `/api/engagement/**` gateway route.

## Item 41: personal goals and todos (implemented)

Branch `feat/goals-and-todos`, cut from development `e66fe2c` (item 40 merged). The
frontend branch of the same name is cut from `6684cb2`.

**Data (V3__goals_todos.sql).**
- `goal`: owner, title (≤ 200), description (≤ 2000), optional `target_date`,
  `progress` 0–100 (CHECK), status ACTIVE/COMPLETED/ARCHIVED, `version`, timestamps and
  `completed_at`. CHECKs keep COMPLETED ⇔ `completed_at`, and COMPLETED ⇒ progress 100.
- `todo`: owner, title, optional `due_date`, `completed` + `completed_at`, optional
  `goal_id`, `version`, timestamps.
- **Same-owner links in the database.** `todo (goal_id, owner_user_id)` references
  `goal (id, owner_user_id)`, so a todo can never point at another user's goal, even
  through a bug in the service. Deleting a goal sets only `goal_id` to null; its todos stay.
- `legacy_import_record (owner, kind, local_id)` → `target_id`, `import_id`: the
  per-record deduplication key for imports.

**API** (owner = authenticated gateway user; never accepted from path or body).

| Method/path | Result |
| --- | --- |
| GET `/goals?status=&page=&limit=` | Own goals. Default statuses ACTIVE+COMPLETED; `status=ARCHIVED` shows the archive |
| POST `/goals` | 201. `{title, description?, targetDate?, progress?}` |
| GET/PUT `/goals/{id}` | PUT replaces `{version, title, description, targetDate, progress, status}`. COMPLETED forces progress 100 |
| DELETE `/goals/{id}?version=` | 204; linked todos are kept, unlinked |
| GET `/todos?filter=OPEN\|DONE\|ALL&goalId=&page=&limit=` | Own todos (default limit 50) |
| POST `/todos` | 201. `{title, dueDate?, goalId?}` |
| GET/PUT `/todos/{id}` | PUT replaces `{version, title, dueDate, completed, goalId}` |
| DELETE `/todos/{id}?version=` | 204 |
| POST `/imports` | One-time import of browser-local records (below) |

All paths are under `/api/engagement`. Responses include `overdue` (computed in the
configured zone), goal todo counts and the todo's goal title. The contract is in
`engagement-service/openapi.json`.

**Rules.**
- Another user's id, a guessed id and a missing id all return the same 404, for read,
  update, delete and as a `goalId` link on create or update. HR and admins have no access.
- A stale `version` returns 409 and changes nothing.
- Progress must be a JSON whole number 0–100: `-1`, `101`, `50.5` and `"abc"` return 400
  (`WholeNumber` stops Jackson from truncating `50.5` to 50). Dates must be between
  2000-01-01 and ten years from today. Titles reject control characters.
- New todos cannot be linked to an archived goal (409). A todo already linked keeps its link.
- The service checks and share-locks the goal before linking, so a concurrent delete
  cannot produce a dangling link.

**Events** (outbox, ids only, no titles, descriptions or progress values):

| Type | When |
| --- | --- |
| `goal.created` | A goal is created through the API |
| `goal.completed` | Status changes to COMPLETED |
| `goal.archived` | Status changes to ARCHIVED |
| `todo.completed` | A todo changes from open to done |
| `personal.imported` | An import created at least one record (`importId`, `userId`, `created`) |

Edits, progress changes, reopenings and deletes publish nothing, so typing or dragging
never produces a stream of messages. No consumer subscribes yet. These are hooks for
later reminders or recognition.

**Legacy import.** `POST /imports` takes
`{importId, goals:[{localId, title, description?, targetDate?, progress?, status?}],
todos:[{localId, title, dueDate?, completed?, goalLocalId?}]}`, up to 200 goals and 500
todos. It runs as one transaction: any invalid record, a duplicate `localId` or an
unknown `goalLocalId` gives 400 and writes nothing. Each record's
`(owner, kind, localId)` is claimed with `INSERT … ON CONFLICT DO NOTHING` before the
row is written. A retry, whether with the same `importId` after a lost response, with
a new `importId`, or as a concurrent duplicate request, returns the first id with
`created: false`. Another user's identical local ids create that user's own records.
A goal the user deleted after importing it is not recreated, and todos that pointed at
it come in unlinked. The browser must keep its local copy until it has this response.

**Frontend finding: there was no legacy data to import.** The spec assumed dashboard
goals and todos stored in `localStorage`. `ems-frontend` had no goals or todos UI, and
`git log -S localStorage` shows that `localStorage` only ever held the auth "user" key,
so no browser can hold such records. Following "add optional import only if real legacy
data is present", the frontend has **no import UI**. The endpoint stays as the backend
contract, tested, for any client that does hold local records. The dashboard goals and
todos panels are therefore new and API-backed, not a rewiring of existing components.

**Dependencies and compatibility.** No new dependencies. The changes are additive: a new
migration (V3) with three new tables, new endpoints under the existing route and new
outbox event types with no consumers. No existing endpoint, table or message changes.
The `/me/goals` and `/me/todos` paths reserved in item 39 were never implemented, and
item 41 uses `/goals` and `/todos`.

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

## Executed evidence — item 40 (25 December 2026)

- Focused: `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,engagement-service,notification-service -am verify`
  passed: ems-common 15 (1 skipped), api-gateway 1, notification-service 23,
  engagement-service 17.
- **`EventIntegrationTest`** (5 tests):
  - Browsing works; three RSVPs from the same user make one row; three withdrawals
    are harmless; withdrawing without an RSVP is a no-op.
  - Retries emit no events; HR-only attendee routes; unknown ids return 404.
  - Five rounds of eight concurrent RSVPs for the last place each give exactly one
    success and seven "full" responses, with `attending == capacity`.
  - Cancellation: reason required, stale version 409, frozen RSVPs, edit and
    re-cancel refused, history created → updated → cancelled, an `event.cancelled`
    payload with only event fields, and notices for exactly the three people still
    going (not the one who withdrew).
  - Schedule, capacity and text validation; an offset is required and normalised to
    UTC; capacity can't drop below `attending`; started events are locked.
  - Upcoming, date-window, status and paging filters.
- **`EngagementMessagingIntegrationTest`** (real RabbitMQ): a cancellation puts one
  `event.cancellation-notice` per current attendee on `ems.events`.
- **`EventNotificationIntegrationTest`**: schedule formatting in the event zone; one
  delivery per attendee despite duplicate messages; waits for the contact snapshot;
  retries after an SMTP failure; one recipient per email.
- **Browser check** (Next dev server, stub gateway, `EventBrowserFixtureTest` on
  disposable PostgreSQL):
  - Employee 8: the cards show Colombo times with the zone. RSVP to a one-place
    event; a repeated RSVP left it at one attendee.
  - Employee 9 saw "Event is full" (disabled), and the API answered 409.
  - Three rounds of simultaneous RSVPs over HTTP each gave exactly one 200 and one
    409.
  - HR: the form refused an end before the start; 07:00 in Colombo was saved as
    01:30Z; editing reloaded 07:00 and kept the time unchanged.
  - HR cancelled an event with a reason. Afterwards RSVPs and withdrawals got 409,
    and an employee trying to cancel got 403. The fixture's outbox held one
    `event.cancelled` plus notices for users 8 and 9, and the history recorded the
    reason.
  - No console errors.
- Frontend: `npx tsc --noEmit`, `npm run lint` (0 errors; the 6 warnings are all in
  files this change doesn't touch) and `npm run build` passed. The zone helpers were
  checked against Colombo, London and New York times, including both DST
  transitions.
- Not exercised: delivery from engagement-service through a live broker into a
  running notification-service and on to SMTP (each half is tested separately);
  real gateway tokens on the new routes; Compose deployment.

## Executed evidence — item 41 (25 December 2026)

**Backend.** `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,engagement-service -am verify`
ended in **BUILD SUCCESS**, with Spotless clean. engagement-service: EngagementIntegrationTest 6,
EngagementMessagingIntegrationTest 5, EventIntegrationTest 5, MessagingConfigTest 1 and
**PersonalIntegrationTest 4**, with no failures. The two opt-in browser fixtures were
skipped. The migration-count assertion in EngagementIntegrationTest was raised from 2 to
3 for V3. `PersonalIntegrationTest` covers:
- Lifecycle and ordering: create, list, page, filter (OPEN/DONE/goal), complete,
  archive, delete-keeps-todos-unlinked, and the exact outbox sequence. Payloads hold only
  ids, `userId` and `occurredAt`.
- Isolation: user 202 and HR get empty lists and 404 for read, update, delete and
  `goalId` filter on user 201's ids. Linking to another user's goal on create or update
  gives 404, and a direct SQL cross-owner link fails on `todo_goal`. `ownerUserId` in
  the body is ignored. Anonymous requests get 401.
- Validation and versions: progress -1, 101, 1000, "abc" and 50.5 give 400 with nothing
  written. Bad dates, titles, UUIDs, limit and status give 400. Stale versions on PUT
  and DELETE give 409. An archived goal refuses new todos with 409.
- Import: the first import creates 4 records. An exact retry creates 0 and skips 4 with
  the same ids. A new import id with an overlapping record creates only the new one and
  links through the earlier goal mapping. Another user's identical local ids create
  separate records. A deleted imported goal is not recreated. Invalid, duplicate or
  unknown-link requests give 400 with nothing written. Only `personal.imported` events
  are published.

**Frontend** (`ems-frontend`, `feat/goals-and-todos`):
- `npx tsc --noEmit` passed.
- `npm run lint` showed 0 errors and the 6 existing warnings, all in untouched files.
- `npm run build` succeeded.
- Types were generated from `engagement-service/openapi.json` into
  `app/(user)/dashboard/contract.d.ts`.

**Browser** (Next dev server, stub gateway on 8080 → disposable `GoalsBrowserFixtureTest`
backend on an empty Testcontainers database, user 8 and then user 9):
- Empty states rendered. A progress of 150 was blocked by the form. A goal ("Learn
  Kotlin", target 2027-03-31, 20%) and a todo linked to it were created through the UI.
- A todo edited behind the UI's back and then ticked with the stale version showed the
  409 message, rolled back the optimistic tick and loaded the server copy. Ticking it
  again succeeded.
- After a reload both records were still there. The goal showed "0 open / 1 done" and
  the Done filter listed the todo.
- After signing out and in as user 9: empty dashboard. Every one of user 8's ids gave 404
  for GET, PUT and DELETE, as a `goalId` link on POST /todos, and as a `goalId` filter
  (0 items).
- Signing back in as user 8 showed both records unchanged. Complete set the goal to
  100% and Completed.

**Not exercised:**
- The real api-gateway with RS256 tokens. Gateway forwarding is unchanged and was
  verified in item 39.
- A real second browser profile. A sign-out and sign-in in the same pane stood in for
  it, and the server is the only store.
- The legacy-import UI, which does not exist because no legacy data exists (see above).
- RabbitMQ delivery of the new event types, which have no consumers. Item 39's
  messaging suite still passes.
