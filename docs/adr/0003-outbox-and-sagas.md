# 0003. Transactional outbox, idempotent consumers and persisted sagas

- Status: Accepted
- Date: outbox in ems-common before item 27; leave approval saga in item 30; backoff release after broker recovery as the item 60 follow-up

## Context

With one database per service ([0001](0001-service-boundaries.md)), a change in one service must
reach others without a distributed transaction. Publishing to RabbitMQ after commit loses the
event if the process dies in between; publishing before commit announces changes that may roll
back. Leave approval touches a balance, a calendar and a request, and must never debit twice or
leave a debit without an approval.

## Decision

- **Outbox.** A service writes its events as rows in `outbox_event` in the same transaction as
  the change. `OutboxPoller` publishes them (publisher confirms on), retries with exponential
  backoff and jitter up to 10 attempts, stops a pass at the first sign the broker is unreachable,
  and releases rows held back by an outage as soon as the broker is back.
- **At-least-once delivery, idempotent consumers.** Each consumer queue retries a failing message
  three times, then parks it for an operator. Handlers marked `@IdempotentConsumer` record the
  event id in `processed_event` in their own transaction, so a redelivery is a no-op.
- **Persisted sagas, not distributed transactions.** Leave approval is a workflow stored in
  leave's database: `DEBIT → CALENDAR → FINALIZE → APPROVED`, each step one local transaction
  that applies its effect and schedules the next. A recovery poller drives due steps from the
  database every second, so a lost message only delays. Failure past 3 attempts or a 30 s
  deadline compensates (`COMPENSATE`: one reversal, reservation released, `APPROVAL_FAILED`).
- **Side effects that cannot roll back** (SMTP, object storage) run from persisted rows after the
  business transaction, never inside it.

## Consequences

- No event is lost while its database survives; no consumer applies an event twice.
- Every handler must be idempotent and tolerate reordering. Sagas must check the current step id
  before acting.
- Latency has a floor set by polling: approval completes in about 2.3–3 s and its notice in about
  4–5 s at low load ([performance.md](../performance.md#what-limits-latency-polling-not-load)).
- Operators need procedures for exhausted outbox rows and parked messages
  ([rabbitmq.md, Replay](../rabbitmq.md#replay), [observability.md, Alerts](../observability.md#alerts)).
- E-mail is at-least-once: a crash after SMTP acceptance can resend (stable `Message-ID`).

## Alternatives considered

- **Two-phase commit / XA** across database and broker: not supported by the stack, and couples
  availability.
- **Change data capture** (Debezium) instead of a polling outbox: lower latency, but adds Kafka
  Connect-style infrastructure; the poller's 1–2 s floor meets the budgets.
- **Choreography only** for leave approval: no single place that knows whether an approval
  finished or must be compensated; rejected in favour of the orchestrating workflow.
