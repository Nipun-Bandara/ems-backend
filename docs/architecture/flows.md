# Flows and delivery guarantees

Three flows that cross service boundaries, drawn from the code. The browser-to-gateway hop
(cookies, the BFF, the header swap) is the same for every call and is drawn once in
[README.md](README.md#authentication-and-the-trust-boundary); below, "gateway" means that hop has
happened.

Conventions in the diagrams:

- **`tx`** boxes are one local database transaction in one service. Nothing spans two services.
- **outbox** means the event is written as a row in the same transaction, and published later by
  that service's `OutboxPoller` ([observability.md, The outbox](../observability.md#the-outbox)).
- Dashed arrows are asynchronous: a message on `ems.events`, delivered at least once.

## The guarantees these flows rely on

| Guarantee | How | Where it is enforced |
|---|---|---|
| A state change and the event announcing it commit together, or not at all | Transactional outbox: the event is a row in the producer's own database | ems-common `OutboxPublisher` |
| Every committed event reaches the broker | The poller retries with backoff (10 attempts, 2 s doubling to 5 min, jitter); exhausted rows stay for an operator and raise `EmsOutboxEventsExhausted`. Rows held back only by a broker outage are released as soon as the broker is back | `OutboxPoller` |
| Delivery is **at least once** | A crash between the broker's confirm and the outbox commit republishes; the listener retries a failing message 3 times, then parks it | `OutboxPoller`, `QueueFactory`, [rabbitmq.md](../rabbitmq.md) |
| Each consumer applies each event **once** | `@IdempotentConsumer`: the event id is recorded in `processed_event` in the handler's own transaction; a redelivery finds it and does nothing | ems-common `IdempotentConsumerAspect` |
| Clients may retry writes safely | Mutations carry an `idempotencyKey` (leave) or an expected `version` (leave decisions, letters); a repeat returns the recorded result, a stale version gets 409 | each service |
| No ordering across event types | Consumers tolerate out-of-order and late events: projections compare versions or timestamps, sagas check the current step id | per consumer, documented with it |

What is **not** guaranteed:

- **Exactly-once side effects outside a database.** An e-mail accepted by the SMTP relay just
  before a crash is sent again on retry. The stable `Message-ID` lets a relay or inbox deduplicate
  it; EMS does not claim more ([leave.md](../leave.md#independent-email-delivery-and-prerequisites)).
- **Read-your-writes across services.** A projection (another service's copy of your data) is
  updated after the event arrives: normally within a few seconds, during a broker outage only after
  it ends. Each service that shows projected data either says how fresh it is (the dashboard,
  below) or uses it only for checks that can wait (eligibility, recipients).

## 1. E-mail verification

```mermaid
sequenceDiagram
    autonumber
    actor U as New user
    participant FE as ems-frontend (BFF)
    participant G as api-gateway
    participant ID as identity-service
    participant MQ as RabbitMQ (ems.events)
    participant NT as notification-service
    participant SMTP as SMTP relay
    participant EMP as employee-service

    U->>FE: sign-up form
    FE->>G: POST /api/auth/register (public route)
    G->>ID: forward (no identity headers)
    rect rgb(235, 245, 255)
    Note over ID: tx: user (unverified, no roles: a roles field is refused) + verification token<br/>+ outbox user.registered {userId, email, username, token}
    end
    ID-->>FE: 201
    ID--)MQ: OutboxPoller publishes user.registered
    MQ--)NT: notification.q
    rect rgb(235, 245, 255)
    Note over NT: tx: processed_event claim, then send the verify mail<br/>(link FRONTEND_URL/auth/verify?token=…)
    end
    NT->>SMTP: verify-email
    U->>FE: opens the link
    FE->>G: GET /api/auth/verify?token=… (public)
    G->>ID: forward
    rect rgb(235, 245, 255)
    Note over ID: tx: token spent, user verified<br/>+ outbox user.verified {userId, email, username, verifiedAt}
    end
    ID-->>FE: 200 (also 200 "already verified" on a repeat)
    ID--)MQ: user.verified
    par each consumer in its own transaction
        MQ--)EMP: employee.q → create the profile
        MQ--)NT: notification.q → welcome mail, recipient projections
    end
    U->>FE: sign in
    FE->>G: POST /api/auth/login (BFF route sets HttpOnly cookies)
    G->>ID: forward (an unverified account gets 403 EMAIL_NOT_VERIFIED)
```

- **Transactions.** Registration and verification are each one identity transaction that also
  writes the event. The e-mail is never sent inside identity's transaction, so an SMTP outage
  cannot fail a registration: the mail waits in RabbitMQ and is sent when the relay recovers.
- **Idempotency.** `GET /verify` is idempotent: a spent token answers 200 "already verified". A
  resend retires earlier tokens and republishes `user.registered` with a new one; notification has
  no separate handler for it. Each consumer deduplicates on the event id.
- **Freshness.** The employee profile appears once employee-service has consumed `user.verified`,
  usually within seconds. The first `SYSTEM_ADMIN` is granted by an operator in the database
  ([identity.md](../identity.md#bootstrapping-the-first-system_admin)); every other role through
  the API, applied at the user's next login or refresh.

## 2. Leave approval, with compensation

```mermaid
sequenceDiagram
    autonumber
    actor M as Manager
    participant G as api-gateway
    participant LV as leave-service
    participant MQ as RabbitMQ (ems.events)
    participant NT as notification-service
    participant ENG as engagement-service
    participant SMTP as SMTP relay

    M->>G: POST /api/leaves/requests/{id}/approve {version, idempotencyKey}
    G->>LV: forward with X-User-Id, X-User-Roles
    rect rgb(235, 245, 255)
    Note over LV: tx: lock request, check reviewer + version<br/>request APPROVAL_IN_PROGRESS, workflow at DEBIT<br/>+ outbox leave.workflow.step {workflowId, stepId}
    end
    LV-->>M: 202 Accepted {workflowId}  (not yet approved)
    loop each step: DEBIT → CALENDAR → FINALIZE
        LV--)MQ: leave.workflow.step (its own queue)
        MQ--)LV: leave.q, or the recovery poller (every 1 s) if the message is late
        rect rgb(235, 245, 255)
        Note over LV: tx: lock request, reload workflow, check current step id<br/>apply the step's effect + advance + audit + next command
        end
    end
    Note over LV: FINALIZE tx: request APPROVED + outbox leave.approved
    LV--)MQ: leave.approved {workflowId, requestId, employeeId, dates}
    par independent consumers
        MQ--)NT: notification.inbox.q → in-app notice (dedupe key leave.approved:requestId)
        MQ--)NT: notification.leave.q → persisted e-mail delivery (one per workflow)
        MQ--)ENG: engagement.q → dashboard leave card
    end
    NT->>SMTP: delivery poller sends, retries forever with backoff
    M->>G: GET /api/leaves/workflows/{workflowId} (poll until APPROVED)

    alt a step fails 3 times, or a required step passes its 30 s deadline
        rect rgb(255, 238, 235)
        Note over LV: COMPENSATE tx: remove the absence, append one reversal<br/>(ledger key reservation:restore:id), release the reservation,<br/>request APPROVAL_FAILED + outbox leave.balance.restored
        end
        LV--)MQ: leave.balance.restored → inbox notice, dashboard
    end
```

- **Transactions.** Every step is one leave-service transaction that applies its effect (the
  debit, the calendar row, the final status), records the audit, advances the workflow and writes
  the next command or event. The calendar lives in leave's own database, so the saga has no
  external participant today; its durable step id is the fencing token for one later.
- **Idempotency.** The approve call is keyed on `idempotencyKey` and the request version: a
  repeated call with the same input returns the original workflow's current state, changed input
  or a stale version gets 409 (the load test
  checked 77 such races, see [performance.md](../performance.md)). A duplicate or late step
  command is ignored because its step id is no longer current. The debit and the reversal each
  have a unique ledger key, so a balance is never debited or refunded twice.
- **Business approval is not notification delivery.** `APPROVED` is committed in the FINALIZE
  transaction, before any notice exists. The in-app notice and the e-mail are separate consumers
  that cannot change leave state and cannot make an approval fail. An SMTP outage leaves the
  approval approved and the e-mail pending; a missing recipient keeps the delivery waiting until
  `user.verified` supplies one. Measured: workflow p95 3.0 s, approval to in-app notice p95 4.9 s
  at 25 users ([performance.md](../performance.md#results)).
- **Recovery.** The recovery poller scans due steps every second from the database, so a lost or
  delayed message only delays a step, and a restart resumes with no in-memory state. The broker
  outage in the load test did not delay approvals at all.
- **Cancellation** of an approved request runs the same engine in reverse
  (`REMOVE_CALENDAR → RESTORE → CANCELLED`) ([leave.md](../leave.md#persisted-orchestrator-and-compensation)).

## 3. Letter: request, reviewed generation, issue

```mermaid
sequenceDiagram
    autonumber
    actor E as Employee
    actor HR as HR reviewer
    participant G as api-gateway
    participant DOC as document-service
    participant W as generation / render workers<br/>(in document-service)
    participant AI as Anthropic API (optional)
    participant S3 as object storage
    participant MQ as RabbitMQ
    participant NT as notification-service

    E->>G: POST /api/documents/letters {type, purpose, recipient}
    G->>DOC: forward
    Note over DOC: tx: request REQUESTED, facts snapshot, history<br/>+ outbox letter.requested
    DOC--)MQ: letter.requested → NT inbox notifies reviewers (not the requester)
    HR->>DOC: POST …/letters/review/{id}/approve {version}
    Note over DOC: tx: compare-and-set → APPROVED_FOR_GENERATION + outbox letter.reviewed
    HR->>DOC: POST …/letters/review/{id}/generate {version, generator: TEMPLATE or AI}
    Note over DOC: tx: request GENERATING + durable job (one per request version)
    W->>W: claim job (SKIP LOCKED, lease)
    opt AI chosen and enabled
        W->>AI: template + placeholder names (+ purpose text), no employee facts
        AI-->>W: structured fields
    end
    Note over W: tx: fill placeholders from the approved facts,<br/>immutable draft version, request DRAFT_READY
    HR->>DOC: edit (new version) and/or approve a draft
    Note over DOC: tx: append-only approval of one draft version<br/>(a newer draft withdraws it)
    HR->>DOC: POST …/letters/review/{id}/pdf {version, draftId}
    Note over DOC: tx: durable render job with a fixed object key
    W->>S3: PUT create-only (If-None-Match: *)
    W->>S3: GET it back, check reference + version on every page
    Note over W: tx: record SHA-256, size, pages
    HR->>DOC: GET …/pdf/{renderId}/preview → short-lived signed URL
    HR->>DOC: POST …/letters/review/{id}/issue {version, renderId}
    DOC->>S3: read again, compare hash, size, structure
    Note over DOC: tx: document registered, immutable letter_issue,<br/>request ISSUED + outbox document.letter.issued
    DOC--)MQ: document.letter.issued → NT inbox "Your letter is ready"
    E->>DOC: GET /api/documents/letters/{id}/issued/download (audited)
```

- **Human review.** No draft becomes a letter without HR approving that exact draft version, and
  no PDF is issued unless it is a render of the approved, newest draft and its bytes still match.
  HR cannot review, generate, approve or issue their own request. AI is off by default; when on,
  it sees the letter type, the template with its placeholder names and, unless
  `LETTER_AI_SHARE_PURPOSE=false`, the employee's purpose text. It never sees a name, date, id or
  other employee fact; those are filled in afterwards from the approved snapshot. Its drafts stay
  labelled AI-assisted through every edit ([ADR 0006](../adr/0006-ai-drafts-human-review.md)).
- **Transactions.** Every decision is a compare-and-set on status and version with a history row,
  in one transaction. Work that talks to something slow (the AI provider, object storage) runs in
  durable jobs outside request threads, with leases so a stopped worker's job is taken over.
- **Idempotency.** One job per request version, one render per draft, create-only objects: a
  retried render finds and verifies the object an earlier attempt stored. Two concurrent issue
  clicks give one 200 and one 409.
- **Storage and the database cannot commit together.** The PDF is written first and checked;
  the issue transaction only references a verified object. A failure in between leaves an unused
  object, never an issued letter without its file.

## Read-model freshness

| Read model | Fed by | How stale it can be | How the UI knows |
|---|---|---|---|
| Dashboard cards (engagement) | lifecycle events, snapshots, 60 s heartbeats | normally seconds; a silent producer is flagged after 3 min | each source carries `FRESH` / `STALE` / `REBUILDING` / `UNINITIALIZED` and timestamps ([dashboard.md](../dashboard.md#response-and-freshness)) |
| Employee, assignment and project copies (leave, timesheet, claim, document, recruitment) | `user.*`, `employee.profile.updated`, org events | seconds; longer while the broker is down | not shown; checks that need them return a clear error until the copy exists, and leave has an admin reconciliation endpoint |
| Notification recipients | `user.verified` | as above | e-mail deliveries wait instead of failing |
| In-app inbox | domain events | seconds | polled by the frontend |

A rebuild replays every producer's current state into the dashboard without stopping it
([dashboard.md, Bootstrap and rebuild protocol](../dashboard.md#bootstrap-and-rebuild-protocol)).
