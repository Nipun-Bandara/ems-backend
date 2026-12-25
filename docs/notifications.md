# Notifications — item 43, notification centre

## PR description and compatibility

notification-service now keeps persistent **in-app notifications**. It also serves the caller's own
inbox at `/api/notifications/**`, which is the first gateway route to this service. That
deliberately ends the earlier rule that the service had no public routes. Everything else on the
service — audit, actuator (except health) and any internal path — stays unrouted, and the service
denies it.

Branch `feat/notification-centre` was cut from development `efc83b5` (items 12–42 merged).

**Dependencies (all versions come from the parent):**
- `spring-boot-starter-security`. Identity comes from the gateway headers through ems-common's
  `GatewayAuthenticationFilter`, as in every other service that serves an API.
- Test only: `spring-boot-starter-webmvc-test` and `testcontainers-rabbitmq`.

**Compatibility:**
- Migration `V11__user_notification.sql` adds one table. No existing table or template changes.
- A new queue, `notification.inbox.q`, with its `.retry` and `.parked` queues, is declared on
  startup and bound to the ten event types listed below. The existing queues and bindings are
  untouched: `notification.q` with `#` for the audit log and identity e-mails, and
  `notification.{leave,timesheet,claim,recruitment,engagement}.q` for e-mail.
- Gateway: a `notification-service` route for `Path=/api/notifications/**` in the development,
  staging and production profiles, plus `NOTIFICATION_SERVICE_URL` (default
  `http://localhost:8091`) in `api-gateway/.env.example`. Deployments must set that variable.
- With security on, anything on port 8091 other than `/actuator/health` and
  `/api/notifications/**` now gets 401 or 403. Nothing called those paths before, because
  nothing else was mapped.
- No producer changes. The reviewer lists come from the `reviewerIds` field added in item 42.
  Events published before that field existed produce no reviewer notices, and nothing is guessed.

## Delivery model

The broker delivers each queue's message to **one** consumer. So every effect that must happen for
an event gets its own path:

| Effect | Queue | Consumer (idempotency name) |
| --- | --- | --- |
| Audit row | `notification.q` (`#`) | `EventRouter` → `AuditConsumer` (`notification.audit`) |
| Identity e-mails | `notification.q` | `EventRouter` → `EventConsumer` (`notification.events`) |
| Domain e-mail outboxes | `notification.<domain>.q` | per-domain consumers (unchanged) |
| **In-app notifications** | **`notification.inbox.q`** | **`InboxConsumer` (`notification.inbox`)** |

Each queue receives its own copy of the event, so the audit row and the in-app record are written
independently. One never blocks or rolls back the other.

### In-app records

`user_notification` has one row per **logical delivery**:
- unique `(recipient_user_id, event_id, channel)`, where `channel` is currently `IN_APP`;
- unique `(recipient_user_id, dedupe_key, channel)`, so the same business fact republished under a
  new event id (for example an outbox replay or a manual republish) still yields one row;
- `ON CONFLICT DO NOTHING` on insert, plus `@IdempotentConsumer` for redelivered event ids.

Rows hold only text that this service composed, built from a few validated fields (dates,
amounts, a vacancy or event title cut to length, control characters removed). Payloads, reasons,
descriptions and anything from `audit_log` are never copied. `target_path` must be one of seven
fixed relative paths. That is checked in Java and again by a CHECK constraint.

| Event | Recipient (taken from the event) | Kind → path |
| --- | --- | --- |
| `leave.request.changed`, action SUBMITTED or ROUTED, status PENDING | `request.approverId`, unless it is the owner | LEAVE_REVIEW → `/leave-management` |
| `leave.request.changed`, action REJECTED | `request.employeeId` | LEAVE_REJECTED → `/leave-management` |
| `leave.approved` (finalized) | `employeeId` | LEAVE_APPROVED → `/leave-management` |
| `leave.balance.restored`, outcome APPROVAL_FAILED | `employeeId` | LEAVE_FAILED → `/leave-management` |
| `timesheet.submitted` | each of `reviewerIds` except the owner | TIMESHEET_REVIEW → `/timesheets/review` |
| `timesheet.decided` | `employeeId` | TIMESHEET_APPROVED or TIMESHEET_REJECTED → `/timesheets` |
| `claim.submitted` | each of `reviewerIds` except the owner | CLAIM_REVIEW → `/claims/review` |
| `claim.approved`, `claim.rejected` | `employeeId` | CLAIM_APPROVED or CLAIM_REJECTED → `/claims` |
| `referral.status-changed` | `referrerUserId` | REFERRAL_IN_REVIEW, REFERRAL_ACCEPTED or REFERRAL_REJECTED → `/referrals` |
| `event.cancellation-notice` | `recipientUserId` | EVENT_CANCELLED → `/events` |

Some events create no in-app notice: a provisional approval (APPROVAL_IN_PROGRESS), a cancellation
or withdrawal by the user, and a referral the user has just submitted. They are acknowledged and
ignored, as are event types the consumer doesn't know.

A known event with an invalid payload (missing or non-positive ids, a bad reviewer list, unknown
outcomes, bad dates or amounts) throws. ems-common then retries it and finally moves it to
`notification.inbox.parked`. The messages behind it keep flowing, and the audit queue records it
either way.

## API

All endpoints act for the caller identified by the gateway. Path and body never name a user.

| Method/path | Result |
| --- | --- |
| GET `/api/notifications/me?page=0&limit=20&unreadOnly=false` | 200 `{items, page, limit, total, hasNext}`, newest first; limit 1–100; 400 for anything else |
| GET `/api/notifications/unread-count` | 200 `{unread}` |
| PATCH `/api/notifications/{id}/read` | 200 `Notification`. Idempotent: the first `readAt` is kept. 404 when the notification is missing **or belongs to someone else**, so its existence is never revealed |
| POST `/api/notifications/read-all?before=<ISO instant>` | 200 `{updated}`. Only the caller's unread rows created at or before `before` (default now), so something arriving after the page loaded stays unread |

Anonymous requests get 401. Other paths on the service get 403. The contract is in
`notification-service/openapi.json`, and the frontend types are generated from it.

## Polling (initial version)

There is no push channel. The frontend polls `unread-count` and the open list every 30 seconds:
- TanStack Query pauses the interval while the tab is hidden (`refetchIntervalInBackground:
  false`).
- Queries are disabled when nobody is signed in, and keyed by user, so signing out stops polling
  and another user's cache is never reused.

## E-mail delivery and duplicates

E-mail stays separate from in-app records, in the per-domain `*_notification_delivery` tables
(items 30–40). Each row has `attempts`, `next_attempt`, `sent_at` and `last_error`, and a poller
sends it with `FOR UPDATE SKIP LOCKED` and bounded exponential backoff. An in-app notice never
waits for SMTP, and an SMTP failure never removes or delays one.

SMTP gives **at-least-once** delivery, not exactly-once. The risky window is after the relay
accepts the message but before `sent_at` commits (for example a crash or a lost connection after
`DATA`). The row then looks unsent and is sent again. To limit the damage, each logical delivery
always uses the same `Message-ID` (for example `<leave-{workflowId}@ems.local>`), so mail clients
and relays that de-duplicate on Message-ID can drop the copy. Some relays don't, and then the
recipient sees the same e-mail twice. That is accepted: a duplicate is preferred to a lost notice.
Identity e-mails (verification, welcome, password) are still sent on the consumer thread with the
behaviour documented in `EventConsumer`.

## Not covered / external prerequisites

- **Staging and release.** "Promote the accepted sprint through staging/main and tag v0.5.0" and
  "Sprint 5 workflows pass on staging" need the merged sprint to be pushed to `staging` and
  `main`. Neither branch has been promoted before (both are still at their initial commits) and
  there are no tags yet. No staging deployment is defined in this repository: CI runs on pull
  requests into `staging` and `main`, and there is no deploy job. That promotion, the tag and any
  staging run are a separate step that needs the owner's approval. They were not done or claimed
  in this item.
- No push (WebSocket or SSE) delivery yet, and no per-user notification preferences.
- There is no retention policy for read notifications.

## Verification evidence

```bash
TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,notification-service -am verify
```

| Verify item | Test |
| --- | --- |
| A leave approval gives one record on replay, with an accurate unread count | `InboxIntegrationTest.leaveApprovalIsOneRecordOnReplayWithAccurateUnreadCountAndOwnerOnlyAccess` |
| Mark-read persists, and another user cannot read or change the notification | same test; `reviewersAndOwnersGetTheRightNoticesAndPagesAndReadAllWork` |
| Audit and notification effects for the same event; unknown events don't poison the queue | `InboxMessagingIntegrationTest` (real RabbitMQ: audit, e-mail outbox and in-app rows; unknown type acknowledged; malformed message parked while later events still land) |
| Only the inbox API and health are served | `InboxIntegrationTest.onlyTheInboxApiAndHealthAreServed` |
