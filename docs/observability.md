# Observability — item 48

Logs, metrics and traces for every EMS service, joined across HTTP and RabbitMQ, with a local
stack to look at them in.

- **Traces:** W3C `traceparent` from the gateway through every service. It crosses RabbitMQ in
  message headers, and crosses the outbox through a column on the outbox row. Spans are exported
  over OTLP to the OpenTelemetry Collector and stored in Tempo.
- **Metrics:** each service serves a Prometheus scrape on a private management port. Custom
  metrics cover outbox age, retries and parked messages, leave approval timeouts and document
  job failures.
- **Logs:** a readable console line carrying `correlationId`, `traceId` and `spanId`. Optionally
  the same events are written as ECS JSON, which the collector ships to Loki.
- **Grafana:** datasources and two dashboards are provisioned from files in the repository. The
  alerts are Prometheus rules.

## Running it locally

```bash
docker compose -f docker-compose.yml -f docker-compose.observability.yml up -d
```

Then start the services as usual (`mvn -pl <service> spring-boot:run`), with two extra variables:

```bash
export EMS_OTLP_ENDPOINT=http://localhost:4318      # send spans to the collector
export EMS_LOG_DIR=$PWD/observability/logs          # also write ECS JSON logs for Loki
```

| What | Where |
| --- | --- |
| Grafana (admin / `ems_local_dev`, local default only) | http://localhost:3001 → Dashboards → EMS |
| Prometheus, including firing alerts | http://localhost:9090/alerts |
| Collector OTLP (what `EMS_OTLP_ENDPOINT` points at) | `localhost:4318` (HTTP), `localhost:4317` (gRPC) |
| Loki, Tempo | Not published; reached through Grafana only |

Every port of the stack is bound to `127.0.0.1`, and none is routed by the api-gateway.

Without `EMS_OTLP_ENDPOINT`, spans are still created and their ids still appear in logs and on
messages, but nothing is exported. Tests and CI therefore never try to reach a collector.

## Versions and dependencies

### Container images (pinned, chosen together in December 2026)

| Image | Version | Role |
| --- | --- | --- |
| `otel/opentelemetry-collector-contrib` | 0.167.0 | Receives OTLP traces, tails the JSON log files, scrubs both, sends traces to Tempo (OTLP gRPC) and logs to Loki (OTLP HTTP). |
| `prom/prometheus` | v3.17.0 | Scrapes the services and RabbitMQ, and evaluates the alert rules. |
| `grafana/loki` | 3.6.24 | Native OTLP ingestion. `trace_id`, `span_id` and `correlationId` are kept as structured metadata, not labels. |
| `grafana/tempo` | 2.10.11 | OTLP receiver and TraceQL. Tempo 3.x was available; the 2.10 line is still patched and has a stable configuration format. |
| `grafana/grafana` | 13.4.1 | Provisioned Prometheus, Loki and Tempo datasources, with trace ↔ log links. |
| `busybox` | 1.37.0 | One-shot: hands the collector's checkpoint volume to the collector's non-root user (uid 10001) before it starts. The collector image is distroless and has no shell to do it itself. |

RabbitMQ (`rabbitmq:4-management`, unchanged) serves its built-in `rabbitmq_prometheus` plugin on
`:15692`, inside the compose network only.

### Maven

These are added to `ems-common`. Every service therefore gets them, and all versions come from
the Spring Boot 4.0.8 BOM.

| Artifact | Version (BOM) | Why |
| --- | --- | --- |
| `spring-boot-starter-actuator` | 4.0.8 | Health and the scrape endpoint, served on the management port. |
| `io.micrometer:micrometer-registry-prometheus` | 1.16.7 | The only way metrics leave the JVM. |
| `spring-boot-micrometer-tracing-opentelemetry`, `spring-boot-opentelemetry` | 4.0.8 | Boot's auto-configuration for Micrometer Tracing on the OpenTelemetry SDK, including the OTLP span exporter. |
| `io.micrometer:micrometer-tracing-bridge-otel` | 1.6.7 | Micrometer Observation → OpenTelemetry spans. |
| `io.opentelemetry:opentelemetry-exporter-otlp` | 1.55.0 | OTLP/HTTP span export. |
| `spring-boot-security`, `spring-security-config`, `spring-security-web` | 4.0.8 / 7.0 | **Optional**. Used only by the management-port security rule; services already have them. |
| `io.opentelemetry:opentelemetry-sdk-testing` | 1.55.0 | Test scope (ems-common, leave-service). Captures spans in memory. |

**Why not `spring-boot-starter-opentelemetry`?** It would also bring in the OTLP metrics
registry, so every metric would leave the JVM twice (pushed over OTLP and scraped by
Prometheus). The parts above are the same Spring-native instrumentation without the second
metrics exporter.

There is no Java agent and no second tracing library. Spans come only from Spring's own
Micrometer observations:

- HTTP server and client requests;
- `RabbitTemplate` sends and listener deliveries, which are switched on in
  `RabbitTopologyConfig`;
- the outbox publish span described below.

## Private endpoints

Each service serves `/actuator/health` and `/actuator/prometheus` on a separate management port.
Nothing else under `/actuator` is exposed. The port is `MANAGEMENT_PORT`, and defaults to the
application port + 10000:

| Service | App | Management |
| --- | --- | --- |
| api-gateway | 8080 | 18080 |
| identity-service | 8081 | 18081 |
| employee-service | 8083 | 18083 |
| org-service | 8084 | 18084 |
| leave-service | 8085 | 18085 |
| timesheet-service | 8086 | 18086 |
| claim-service | 8087 | 18087 |
| recruitment-service | 8088 | 18088 |
| engagement-service | 8089 | 18089 |
| document-service | 8090 | 18090 |
| notification-service | 8091 | 18091 |

**Behaviour change:** `/actuator/health` is no longer served on the application ports. Probes
and health checks must use the management port. No Dockerfile, CI job or compose file in this
repository used the old path. The gateway's public allow list no longer includes `/actuator/health/**`, so
that path on port 8080 now needs a login like any other.

Spring Boot applies a service's own security filter chain to its management port too, and that
chain wants gateway identity headers. ems-common's `ManagementSecurityAutoConfiguration`
therefore adds a first chain that matches only requests served by the management server:

- it permits health and the scrape and denies everything else;
- it is registered only when the management port really differs from the application port;
- with a single port, the service's own rules apply, and the scrape stays closed.

The management port carries no login. What keeps it private is that it is never routed by the
gateway and must only be reachable from the monitoring network. In a deployment, do not publish
it, and restrict it by network policy or security group.

## Context propagation

### HTTP

`traceparent` (W3C) is read on every inbound request and written on every outbound one. Only W3C
is produced; W3C and B3 are both accepted. The gateway is Spring Cloud Gateway (server WebMvc),
so its proxied calls carry the gateway's span as their parent.

`X-Correlation-Id` is kept separately. It is a short, human-quotable id that the gateway echoes
to clients:

- **Gateway:** `CorrelationIdFilter` now passes the id on as a request header. The gateway
  therefore forwards the id it minted, where before each downstream service would mint its own.
- **Validation:** an inbound id must be 1–64 characters of `[A-Za-z0-9._-]`, or it is replaced.
  It ends up in every log line and on every message, so free text is not accepted.
- **On spans:** HTTP server and client spans, RabbitMQ send and receive spans and outbox publish
  spans, and leave's workflow recovery spans, carry it as `ems.correlation_id` (`CorrelationIdObservationFilter`). In Grafana → Explore
  → Tempo, the TraceQL query `{ span.ems.correlation_id = "<id>" }` finds the request's trace.
  It is a high-cardinality value, which Micrometer puts on spans only, never on metrics.

### RabbitMQ

`RabbitTemplate` and the shared listener container factory have Micrometer observation enabled:

- **Producer:** each send is a span, and it writes `traceparent` into the message headers.
- **Consumer:** each delivery continues that context in a consumer span.

`X-Correlation-Id` keeps travelling in its own header, as before. The envelope
(`EventEnvelope`) is unchanged: trace context travels in headers, so consumers need no change.

Retries and parking keep the context. The in-process retries happen inside the same delivery,
and the `.parked` republish copies the original headers.

### The outbox

The outbox is where context used to be lost. A row is written in the request's transaction, but
published later by a scheduler thread, which may be on another instance, and may be on the
fifth attempt after a broker outage.

1. `OutboxPublisher` stores the current span's `traceparent` in the new nullable
   `outbox_event.trace_parent` column, next to `correlation_id`.
2. `OutboxPoller` opens an `outbox publish` span with the stored `traceparent` as its parent for
   every attempt. Its attributes are `ems.event.type`, `ems.outbox.attempt` and
   `ems.correlation_id`, and it restores
   the correlation id. The `RabbitTemplate` send inside it is that span's child.
3. A failed attempt ends its span with an error. The next attempt is another child of the same
   origin, so a delayed publish still lands in the trace of the request that caused it.

Only `traceparent` is stored: 55 fixed characters, validated against the W3C version-00 format.
`tracestate` and baggage are not persisted. A malformed or missing value starts a new trace
instead of being trusted.

**Schema.** `outbox.sql` is checksummed by every service's Flyway history, so it is not edited.
The column comes from a second shared script, `db/common/outbox-trace-context.sql`, applied by
one-line migrations extending `OutboxTraceContextMigration`, in each service's next free slot:

| Service | Migration |
| --- | --- |
| claim-service | `V4__outbox_trace_context` |
| document-service | `V6__outbox_trace_context` |
| employee-service | `V6__outbox_trace_context` (its outbox table came from `V1__init.sql`) |
| engagement-service | `V5__outbox_trace_context` |
| identity-service | `V8__outbox_trace_context` |
| leave-service | `V6__outbox_trace_context` |
| notification-service | `V12__outbox_trace_context` |
| org-service | `V6__outbox_trace_context` (its outbox table came from `V1__init.sql`) |
| recruitment-service | `V4__outbox_trace_context` |
| timesheet-service | `V5__outbox_trace_context` |

The script is `ADD COLUMN IF NOT EXISTS`, with no backfill and no lock beyond the instant
`ALTER`. Rows written before it simply publish under a new trace.

**Scheduled tasks.** Their observations are switched off
(`management.observations.enable.tasks.scheduled=false`). The outbox, workflow and job pollers
run every one or two seconds, and a trace per poll would bury the traces that matter.

**Leave's approval workflow.** An approval or cancellation advances step by step. Each step is
either a `leave.workflow.step` command delivered through the outbox, or picked up by
leave-service's `WorkflowRecovery` poller (every second, on by default) when it is due. The
poller usually gets there first, on a scheduler thread with no request context. So the workflow
row keeps its origin as well:

- `leave_workflow.trace_parent` and `leave_workflow.correlation_id` (leave-service
  `V7__workflow_trace_context.sql`, both nullable) are written when the workflow starts, from
  the approving request. Only a well-formed correlation id is stored.
- For each due step, `WorkflowRecovery` restores that correlation id and opens a
  `leave workflow recovery` span under the stored `traceparent`. Its attributes are
  `ems.workflow.state`, `ems.workflow.attempt` and `ems.correlation_id`. The outbox rows the step writes inherit both,
  so `leave.approved`, and notification-service's handling of it, stay in the approval's trace.

ems-common exposes the `TraceContextCarrier` it uses for the outbox as a bean for this.
Workflows started before the migration have no stored origin and advance in a new trace.

## Logs

- **Console:** the default Boot pattern plus `[correlationId,traceId,spanId]`.
- **File** (when `EMS_LOG_DIR` is set): `<dir>/<application>.json` in Boot's ECS structured
  format. Fields: `@timestamp`, `log.level`, `log.logger`, `process.thread.name`,
  `service.name`, `service.environment` (`EMS_ENVIRONMENT`, default `local`), `message`,
  `correlationId`, `traceId`, `spanId`, and `error.*` for exceptions.

**What is kept out:**

- **Bodies:** request and response bodies and event payloads are never logged by the shared
  code.
- **Message bodies in exceptions:** Spring AMQP prints a message body only below 50 bytes, and
  every EMS envelope is longer.
- **In the collector:** a log record keeps only `correlationId`, the logger and the exception
  fields; anything a library adds later is dropped. Query strings are stripped from span URL
  attributes (`url.query`, `url.full`, `http.url`), so a one-time token in a link never reaches
  Tempo.
- **Tokens:** no Authorization header, cookie or token value is logged, and the observation
  conventions do not record headers.

**Known remaining personal data in logs** (unchanged here, outside this item's scope): three
existing log lines name a user's email address. The collector masks any address in a log body
or stack trace as `<email>` before Loki stores it, but the services' own console and JSON files
still contain them:

- identity-service `UserRegisteredListener`;
- notification-service `EventConsumer`;
- notification-service `TemplatedMailer`.

## Metrics

All application metrics carry `application` and `environment` labels. User, employee, request,
event and workflow ids are never labels. HTTP metrics use the route template (`uri="/api/leaves/requests/{id}/approve"`),
not the raw path.

| Metric | Labels | Meaning |
| --- | --- | --- |
| `ems_outbox_pending` | — | Unsent outbox rows still being retried. |
| `ems_outbox_oldest_age_seconds` | — | Age of the oldest such row; grows while the broker is unreachable. |
| `ems_outbox_exhausted` | — | Unsent rows that used every attempt. |
| `ems_outbox_publish_total` | `result` (sent/failed), `event_type` | Publish attempts. Event types are a fixed set of routing keys. |
| `ems_messaging_listener_failures_total` | `queue` | Failed listener attempts, i.e. retries. |
| `ems_messaging_parked_total` | `queue` | Messages parked after their last retry. |
| `ems_leave_workflow_timeouts_total` | — | Approvals compensated after a step deadline or retry limit. |
| `ems_leave_workflow_overdue` | — | Unfinished approvals already past their step deadline. |
| `ems_leave_workflow_active` | — | Unfinished approvals. |
| `ems_document_job_failures_total` | `job` (letter_generation, letter_render) | Jobs that failed after their last attempt. |
| `ems_document_job_backlog` | `job` | Jobs queued or running. |
| `ems_document_job_oldest_queued_age_seconds` | `job` | Wait of the oldest due, unclaimed job. |

The outbox, workflow and job metrics are read from each service's own tables at scrape time.
They are correct after a restart and agree across instances, and a failing query reports `NaN`
instead of failing the scrape.

Standard metrics also used by the dashboards:

- `http_server_requests_seconds_*`, with histograms enabled;
- `jvm_*`;
- `hikaricp_connections_*`;
- `spring_rabbit_listener_seconds_*`;
- RabbitMQ's `rabbitmq_detailed_queue_messages`.

## Dashboards

Saved definitions live in `observability/grafana/dashboards/`. They are provisioned read-only
into the **EMS** folder.

- **EMS — Services** (`ems-services.json`):
  - HTTP: request rate, 5xx ratio, p95 latency per service, slowest endpoints, status mix;
  - JVM: heap, GC, threads, CPU and uptime;
  - Database pools: active and idle, waiting threads, acquire time, usage, timeouts.
- **EMS — Messaging, workflows and jobs** (`ems-messaging.json`):
  - firing alerts;
  - outbox: age, pending, publish attempts, exhausted;
  - consumer retries, parked counts, `.retry` and `.parked` queue depth, listener time, work
    queue depth;
  - leave approval timeouts, overdue and active;
  - document job failures, backlog and wait;
  - warning and error logs from Loki.

Both have `environment` and `service` filters.

## Alerts

The rules are in `observability/prometheus/alerts.yml` and can be seen at
http://localhost:9090/alerts. Locally there is no Alertmanager. Routing alerts to people is a
deployment concern.

| Alert | Fires when |
| --- | --- |
| `EmsOutboxBacklogAging` | Any service's oldest unsent event is older than 60s, for 30s. |
| `EmsBrokerUnreachable` | RabbitMQ's exporter is down for 1m. |
| `EmsOutboxEventsExhausted` | Any outbox row has used every attempt. |
| `EmsMessagesParked` | Any message was parked in the last 10m. |
| `EmsLeaveApprovalTimedOut` | Any approval was compensated after a timeout in the last 15m. |
| `EmsDocumentJobsFailing` | Any letter job failed for good in the last 30m. |
| `EmsHttpErrorRate` | A service answers more than 5% of its requests with 5xx for 5m (with real traffic). |
| `EmsServiceDown` | A service's management port has not been scraped for 2m. |

### Outbox backlog

Events are committed but not reaching RabbitMQ:

1. Check `EmsBrokerUnreachable` and `docker compose ps rabbitmq`.
2. Check the service's "Could not publish outbox event" warnings in Loki.

Requests keep succeeding. Once the broker is back, each instance's poller notices within a
pass (2 s) and publishes the backlog, including rows that backed off during the outage; rows
of an instance that restarted meanwhile wait out their backoff (at most 5 minutes). The alert
clears when the backlog drains.

### Outbox exhausted

Find the rows:

```sql
SELECT id, type, attempts, created_at FROM outbox_event
WHERE sent_at IS NULL AND attempts >= 10;
```

Fix the cause, then set `attempts = 0, next_attempt_at = now()` for those ids.

### Parked messages

1. The message is in `<service>.parked`, with `x-exception-*` headers.
2. Open its trace or logs: the headers keep `traceparent`.
3. Fix the cause, then replay it with `deploy/platform/rabbitmq/tools/replay-parked.sh`, which
   republishes to that service only, waits for the confirm and writes an audit record
   ([rabbitmq.md, Replay](rabbitmq.md#replay)). Do not move messages by hand.

### Saga timeouts

An approval step missed its 30s deadline or its retry limit, and the request was rolled back to
APPROVAL_FAILED. The usual cause is that step commands are not being delivered, so check the
outbox alerts first.

### Job failures

Read `last_error` on the job: `storage_unavailable`, `timeout`, `render_error`, and so on. HR can
prepare the letter again once the cause is fixed.

### HTTP errors

Open the HTTP panels, then search Tempo for `status=error` spans of that service.

### Service down

Locally this usually means the service is not running. Otherwise, check its process and its
management port.

### Trying the alerts

`EmsOutboxBacklogAging` is the test alert:

1. Start the stack and the services.
2. Stop the broker:

   ```bash
   docker stop ems-rabbitmq
   ```

3. Do anything that publishes an event, for example submit a leave request.
4. `ems_outbox_oldest_age_seconds` for that service climbs. After about 90s the alert is
   pending, then firing (`EmsBrokerUnreachable` fires too).
5. Start the broker again:

   ```bash
   docker start ems-rabbitmq
   ```

6. Within a pass or two of the broker returning the poller publishes the backlog, the age
   drops to 0, and both alerts resolve.

## One trace: gateway → leave workflow → RabbitMQ → notification

Recorded on 2026-12-25 against the local stack, with identity-service, api-gateway,
leave-service and notification-service running from their jars, `EMS_OTLP_ENDPOINT` and
`EMS_LOG_DIR` set, and leave-service on its default settings (step commands and the recovery
poller both on). Two throwaway accounts (an employee and their manager) were created through the
gateway and verified through MailHog. The employee's manager link and a 10-day entitlement were
seeded in the local `leave_db`.

1. The employee submits a request through the gateway (`201 PENDING`).
2. The manager approves it through the gateway with `X-Correlation-Id: obs48-approval-4`. The
   response is `202` and echoes the same id. The request reaches `APPROVED`.
3. In Grafana → Explore → Tempo, `{ span.ems.correlation_id = "obs48-approval-4" }` returns one
   trace. Leaving out the security filter spans and the gateway's Redis rate-limit call:

```
    0.0ms api-gateway          SERVER   http post /api/leaves/**
    4.2ms api-gateway          CLIENT   http post
    6.0ms leave-service        SERVER   http post /api/leaves/requests/{id}/approve
  168.0ms leave-service        INTERNAL leave workflow recovery                      DEBIT
  486.5ms leave-service        INTERNAL outbox publish                               leave.workflow.step
  487.1ms leave-service        PRODUCER ems.events/leave.workflow.step send
  489.3ms leave-service        INTERNAL outbox publish                               leave.balance.changed
  490.1ms leave-service        PRODUCER ems.events/leave.balance.changed send
  491.1ms leave-service        INTERNAL outbox publish                               leave.workflow.step
  497.0ms leave-service        PRODUCER ems.events/leave.workflow.step send
  499.8ms leave-service        CONSUMER leave.q receive
  511.9ms notification-service CONSUMER notification.q receive
  521.9ms notification-service CONSUMER notification.q receive
  528.2ms leave-service        CONSUMER leave.q receive
  531.9ms notification-service CONSUMER notification.q receive
 1194.0ms leave-service        INTERNAL leave workflow recovery                      FINALIZE
 2521.6ms leave-service        INTERNAL outbox publish                               leave.workflow.step
 2522.0ms leave-service        PRODUCER ems.events/leave.workflow.step send
 2522.8ms leave-service        INTERNAL outbox publish                               leave.approved
 2523.6ms leave-service        PRODUCER ems.events/leave.approved send
 2524.6ms notification-service CONSUMER notification.q receive
 2525.8ms notification-service CONSUMER notification.inbox.q receive
 2526.1ms notification-service CONSUMER notification.leave.q receive
 2529.1ms leave-service        CONSUMER leave.q receive
 2539.0ms notification-service CONSUMER notification.q receive
```

   - **HTTP:** the gateway's server and client spans, then leave-service's approve endpoint.
   - **Recovery:** `leave workflow recovery` spans are the poller advancing the DEBIT and FINALIZE
     steps on its own thread, back in the approval's trace through the `traceparent` stored on
     the workflow row.
   - **Outbox:** each `outbox publish` span is a row the step wrote, published by the outbox
     poller. Its gap from the step (about 0.3–1.3s) is the outbox poll interval.
   - **Messaging:** the `leave.approved` send reaches notification-service's
     `notification.leave.q` and `notification.inbox.q` consumers in the same trace.

   Of the trace's 30 spans, 29 carry `ems.correlation_id`. The exception is the gateway's Redis
   `incr`, which runs before the correlation id is set.
4. In Loki, `{service_name=~".+"} | correlationId="<id>"` returns every log line written for
   that id across services, each with a `trace_id` link to Tempo. The approval path writes no
   log lines at INFO, so a sign-up was used for this check: identity-service and
   notification-service lines came back with one shared `trace_id`.

## Failure behaviour

**Collector or Tempo down.** Spans are batched in memory with a bounded queue (2048) and
exported in the background. A failed export logs a warning and drops that batch. The request
that produced the spans is not affected. `LeaveTracePropagationTest` exports to a closed port
while approving a leave request end to end.

**Loki down.** The collector retries and then drops. Services only append to a local file, so
they are unaffected.

**Prometheus down.** Nothing is pushed, so services are unaffected.

**Metrics queries failing.** They return `NaN` and do not fail the scrape.

**Trace context malformed or missing.** A new trace starts; the work itself is never refused.

## Verification

Run on 2026-12-25.

| Check | Result |
| --- | --- |
| Full backend build, `TESTCONTAINERS_RYUK_DISABLED=true mvn -B verify` | All 14 modules pass. Run in two parts across a reboot: ems-common to notification-service, then `-rf :org-service` (209 tests, 0 failures, 10 skipped). This was before the leave recovery fix; a full rerun after it was stopped and not repeated, so only ems-common and leave-service were re-tested. |
| ems-common unit tests (trace carrier, defaults, correlation filter, span tagger) | 29 run, 0 failures, 1 skipped (storage, needs MinIO). |
| `LeaveWorkflowRecoveryTraceTest` | 1/1. Recovery poller on, step commands off, so the poller drives every step: the workflow row stores the caller's trace and correlation id, every outbox row of the approval (including `leave.approved`) carries both and is sent, and the recovery and publish spans are in the caller's trace and tagged. With `WorkflowRecovery` reverted to the base commit, the same test fails: every row after the first step has a null correlation id and trace. |
| leave-service and ems-common test suites, after the recovery fix | leave-service 27 run, 0 failures, 1 skipped; ems-common 29 run, 0 failures, 1 skipped. |
| `LeaveTracePropagationTest` | 2/2. A real HTTP approval with a caller `traceparent`; every outbox row carries the trace and correlation id and is sent; the trace has the server span (tagged with the correlation id), an outbox publish span per row, producer spans under them and a tagged consumer span; span export goes to a closed port and the approval still completes; scrape and health only on the management port. |
| Stack comes up | All containers run. Grafana's Prometheus, Loki and Tempo datasources report healthy; both dashboards are provisioned; Prometheus loads all 8 rules. |
| Trace by correlation id | See "One trace" above. |
| Broker stopped | `docker stop ems-rabbitmq` at 21:55:02; a leave request submitted during the outage still returned `201`. `ems_outbox_oldest_age_seconds` rose 5 → 120s; `EmsBrokerUnreachable` fired at 21:56:32, `EmsOutboxBacklogAging` went pending at ~90s and fired at 21:57:02. |
| Broker restored | `docker start` at 21:57:08. Both stuck rows were sent at 21:59:17 (attempt 8, after backoff), the age dropped to 0, and all alerts had resolved by 21:59:39. |
| Collector stopped | Three requests through the gateway with `ems-otel-collector` stopped all returned `200`. |
| Log inspection | Every JSON and console log of the four services was searched: no canary reason text, JWT, `Bearer` header, test password or `"payload"` field. Email addresses appeared only in the three known lines; after the collector change, Loki stores them as `<email>`. |
| Monitoring off public routes | On port 8080, `/actuator/health` → 401 and `/actuator/prometheus` → 401 (the gateway's public allow list no longer has `/actuator/health/**`). On the management ports, health → 200 and the scrape → 200; `/actuator/env` refused. |

Not exercised: the other seven services under the live stack (their scrapes show as down);
alert delivery to people (no Alertmanager locally); production-like retention and sizing.

Seen in passing, existing and unrelated: the gateway's RabbitMQ health check fails because the
gateway has no broker credentials, so its health is `DOWN`. Sign-up with an explicit `roles`
list returns a 500 from identity-service.
