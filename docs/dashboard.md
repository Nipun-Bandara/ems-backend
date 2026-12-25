# Dashboard aggregate — item 42

## PR description and compatibility

The dashboard read model lives in **engagement-service**; no new service was added. The service
keeps a versioned projection of the leave, timesheet, claim and vacancy records it needs. The
projection is fed by those services' lifecycle events and by a resumable replay of their history.
Engagement's own events, goals and todos are read from local tables. `GET
/api/engagement/dashboard/me` reads only engagement_db: it makes no calls to other services, and
the gateway does no fan-out (no gateway change at all).

Branch `feat/dashboard-aggregate` was cut from development `efda2a4` (items 30–41 merged).

**Dependencies.** None are new. Producers already had ems-common, AMQP and Jackson 3. Their
heartbeat uses Spring's `@Scheduled` from spring-context, which they already depend on.

**Compatibility.**
- Every producer change is additive. New fields are ignored by consumers that don't know them,
  and the new event types are routed only to queues that bind them (`engagement.q`, plus each
  producer's own queue for its replay continuation).
- `leave.approved` and `leave.balance.restored` keep all their old fields. They gain `request`,
  the full request snapshot including `status` and `version`.
- `timesheet.submitted` and every `claim.*` event gain `reviewerIds`.
- `claim.withdrawn` is new. Withdrawing a claim previously published nothing.
- `leave.balance.changed` is new. It is published by allocate, adjust, reserve, settle and
  restore.
- Leave, timesheet, claim and recruitment add no schema migrations. Each gains a
  `dashboard` package with a replay feed and a heartbeat.
- Engagement adds migration `V4__dashboard.sql`, which creates four new tables. Nothing existing
  changes.
- Producer outbox rows grow by one `dashboard.heartbeat` per minute per service. The shared
  outbox has no retention job (true before this item too). Operators who prune `sent_at IS NOT
  NULL` rows should include these.
- `engagement.q` gains the bindings below. The queue already exists, and RabbitMQ adds bindings
  to it in place.
- Deployment, Compose and CI are outside this task's file scope, and nothing was deployed.

**Recruitment was not deferred**, so the vacancy widget and its subscription are included. Its
card is computed only from replayed or live `vacancy.*` events, never invented.

**"Task" events.** No task domain exists in the backend; the closest are goals and todos, which are
engagement's own tables. No task subscription was added.

## API

| Method/path | Permission | Result |
| --- | --- | --- |
| GET `/api/engagement/dashboard/me` | Any authenticated identity | 200 `Dashboard`; 401 anonymous |
| POST `/api/engagement/admin/dashboard/rebuilds` body `{"sources":["leave",…]}` (optional; default all) | SYSTEM_ADMIN | 202 `Rebuild`; 400 unknown source; 409 a rebuild is already running |
| POST `/api/engagement/admin/dashboard/rebuilds/{id}/resume` | SYSTEM_ADMIN | 202 `Rebuild`; 404; 409 already completed |
| GET `/api/engagement/admin/dashboard/rebuilds` and `/{id}` | SYSTEM_ADMIN | 200 progress per source |

The schemas are in `engagement-service/openapi.json`; the frontend types are generated from it.

**User scoping.** Every per-user number is filtered in SQL by the gateway identity:
- `owner_user_id = caller` for one's own items;
- `reviewer_ids @> [caller] AND owner_user_id <> caller` for review counts.

No endpoint accepts another user's id. HR and admins see only their own dashboard too; their
review counts come from the producers' reviewer rules.

## Response and freshness

`Dashboard` holds `generatedAt`, `timezone`, `today`, `sources[]` and these cards: `leave`,
`timesheets`, `claims`, `reviews`, `vacancies`, `events` and `goals`. Every `sources[]` entry has:

| Field | Meaning |
| --- | --- |
| `status` | `FRESH`, `STALE`, `REBUILDING` or `UNINITIALIZED` |
| `lastHeardAt` | The last event or heartbeat from that producer |
| `updatedAt` | The last projected change |
| `initializedAt` | When the first full replay completed |
| `rebuild` | `{received,total}` while a replay runs |

- **UNINITIALIZED.** No complete replay yet, so the card is `null` and its review count is
  `null`. The UI says the data is still loading. Live events alone never make a source look
  complete, so existing users never see an empty card that is really "unknown".
- **STALE.** The producer has been silent for longer than `ems.dashboard.stale-after` (default
  3m, which is three missed 60s heartbeats). The last known values are still returned, flagged
  as stale. A stopped producer therefore never shows up as a zero, and the endpoint still answers
  200.
- **REBUILDING.** A replay is in progress. The last complete values stay visible.

The reads run in a single REPEATABLE READ, read-only transaction, so the cards are consistent
with each other.

### Card rules

- **Leave.**
  - `pending` = PENDING.
  - `finalizing` = APPROVAL_IN_PROGRESS: the approver has approved, but the balance and calendar
    workflow has not finished. **It is never counted as approved.**
  - `upcomingApproved` = APPROVED, ending today or later. Only the workflow's finalization (the
    `leave.approved` snapshot or a replay) produces APPROVED.
  - `balances` are the producer's own balance arithmetic for the current year.
- **Timesheets.** `submitted` = SUBMITTED. `returned` = REJECTED and not yet resubmitted.
- **Claims.** `submitted` and `submittedTotals` are per currency, as decimal strings.
- **Reviews.** Items in the reviewable status whose `reviewerIds` contain the caller.
  - Leave: the request's `approverId` while PENDING.
  - Timesheet and claim: the producer's own inbox eligibility SQL (`ReviewScope.ELIGIBLE` and
    `EmployeeScopeStore`), evaluated when the event is published.
- **Vacancies.** OPEN, and the closing date is today or later.
- **Events.** PUBLISHED events overlapping the next 30 days, counted from local tables, plus the
  caller's GOING RSVPs and the next three.
- **Goals.** Active goals and goals past their target date; open, overdue and due-today todos,
  using the service time zone.

## Projection and idempotency

The projection is the table `dashboard_item(kind, item_id)`. Its columns are `owner_user_id`,
`status`, `version`, `reviewer_ids`, `data` (only the fields above, never request reasons or
claim descriptions), `source_updated_at`, `projected_at` and `seen_rebuild`.

- **Live events** carry their aggregate's version. An upsert lands only if its version is
  **greater** than the stored one. Redeliveries, reordered events and older versions are no-ops.
  This applies on top of `@IdempotentConsumer("engagement.dashboard")`, which drops repeated
  event ids. A balance version is the count of the entitlement's ledger rows plus its
  reservations' state changes. That count rises with every change and is the same whether it is
  computed live or replayed.
- **Replayed snapshots** use the same mapping and guard. In addition, an equal-version snapshot
  from the *running* rebuild marks the row `seen_rebuild`. When a source's last page arrives,
  rows of that source projected before the rebuild started and not seen in it are deleted (they
  no longer exist at the producer). Rows written by live events during the rebuild are kept.
- **Malformed payloads** (missing ids, owners or versions) throw an error. The message then goes
  through ems-common's retry and parking path instead of being half-applied. A legacy
  `leave.approved` without `request` is skipped with a warning; it is never guessed.

## Event schemas consumed (`engagement.q` bindings)

| Routing key | Producer | Fields used |
| --- | --- | --- |
| `leave.request.changed` | leave | `request{id, employeeId, approverId, startDate, endDate, calculatedDays, status, version}` |
| `leave.approved`, `leave.balance.restored` | leave | **new** `request{…}` as above |
| `leave.balance.changed` (**new**) | leave | `{balance{id, employeeId, typeId, typeName, year, entitlement, adjustments, taken, reserved, available}, version}` |
| `timesheet.submitted` | timesheet | `id, employeeId, weekStart, status, version`, **new** `reviewerIds[]` |
| `timesheet.decided` | timesheet | `sheetId, employeeId, weekStart, outcome, version` |
| `claim.submitted/approved/rejected`, **new** `claim.withdrawn` | claim | `id, employeeId, currency, total, status, version`, **new** `reviewerIds[]` (empty unless SUBMITTED) |
| `vacancy.opened/updated/closed` | recruitment | `vacancyId, version, status, title, location, closingDate` |
| `dashboard.snapshot` (**new**) | all four | see below |
| `dashboard.heartbeat` (**new**) | all four | `{source, sentAt}`; updates `last_heard_at`, which never moves backwards |

## Bootstrap and rebuild protocol

All messages go through the transactional outbox. No service calls another directly, and no
service reads another's database.

1. Engagement records a rebuild in `dashboard_rebuild` and `dashboard_rebuild_source`, then
   publishes `dashboard.rebuild.requested {rebuildId, sources[], resume{source:{cursor,sent}}}`.
   A unique partial index allows only one running rebuild.
2. Each named producer pages through its own records, 200 per page, in id order:
   - leave sends balances (`B:` cursor), then requests (`R:` cursor);
   - drafts are never sent.
3. For each page the producer publishes `dashboard.snapshot {rebuildId, source,
   items[{kind,data}], cursor, sent, total, done}`. While not done, it also publishes
   `dashboard.replay.<source>` (the same rebuild, the next cursor) to its own queue. Each page
   is a separate transaction, so a crash loses at most one page, and that page is retried by
   the broker.
4. Engagement projects each page and records `received`, `total`, `pages`, `resume_cursor` and
   `last_progress_at`. On `done` it reconciles removals, sets `initialized_at`, and completes the
   rebuild when every source is done.
5. **Resume.** `POST …/{id}/resume` publishes a new request that carries each unfinished
   source's last recorded cursor. Already-projected items are no-ops under the version guard.
   A source with no page for `ems.dashboard.rebuild-stall-after` (default 2m) is reported as
   `stalled: true`.
6. **Bootstrap.** When engagement starts with messaging enabled, it requests a rebuild
   (reason BOOTSTRAP, actor 0) of every source without `initialized_at`. No rebuild is
   requested if one is already running. Disable this with `ems.dashboard.auto-bootstrap=false`;
   SYSTEM_ADMIN rebuilds remain available.

Engagement settings: `ems.dashboard.stale-after` (3m), `rebuild-stall-after` (2m),
`auto-bootstrap` (true) and `listener-auto-startup` (true). Producer settings:
`ems.dashboard.heartbeat-interval` (60s) and `heartbeat-initial-delay` (10s).

## Not covered / limits

- Reviewer lists are captured when the event is published. A later reviewer change (a new
  manager or role) is reflected at the item's next event or at the next rebuild. Until then the
  review count can drift; the producer inboxes remain authoritative.
- While a leave request is APPROVAL_IN_PROGRESS, its reservation is visible in the producer's
  balance (`reserved`). The card shows that, with the request listed as "being finalized" rather
  than approved.
- No task domain exists, so there is no task widget.
- The producers' existing domain tests run with messaging disabled. The broker path is covered
  in engagement's `DashboardMessagingIntegrationTest` and in the leave suite, which runs a real
  replay chain through RabbitMQ.

## Verification evidence

See the PR body for the command output. Commands:

```bash
TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,engagement-service -am verify
```

```bash
TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,leave-service,timesheet-service,claim-service,recruitment-service -am verify
```

| Verify item | Test |
| --- | --- |
| A finalized approval changes the dashboard; duplicate and older events do not | `DashboardIntegrationTest.finalizedApprovalChangesCountsAndDuplicateOrOlderEventsDoNot`, and the broker version in `DashboardMessagingIntegrationTest` |
| A rebuild reproduces source totals from seeded history, and resumes | `DashboardIntegrationTest.rebuildIsAuthorizedResumableAndReproducesSourceTotals`; producer replay tests in the leave, timesheet, claim and recruitment suites |
| A stopped producer: reads still work, staleness is visible, counts stay user-scoped | `DashboardIntegrationTest.stoppedProducerIsReportedStaleWhileReadsKeepWorking`, plus the scoping assertions in the rebuild test and `localEventAndGoalCardsAreUserScoped` |
| Browser | `DashboardBrowserFixtureTest` (opt-in, `DASHBOARD_BROWSER_FIXTURE=true`) with the frontend dashboard |
