# Resilience: bounded calls, bulkheads and recovery

Every synchronous call EMS makes to something outside its own process has a deadline, a cap on
how many callers can wait on it, and a known outcome when it fails. Nothing failing outside
turns into a success inside: a token that cannot be checked is refused, a draft or an email
that could not be produced stays pending or failed, and the way to resume it is written down
here.

Related: [observability.md](observability.md) for the dashboards and alerts these metrics
feed.

## Which calls leave the process

| Boundary | Caller | Client | Where it runs |
|---|---|---|---|
| JWK Set (identity-service) | api-gateway `JwtTokenValidator` | Nimbus `DefaultResourceRetriever` | Request thread, only when the cached key set is missing, expired or lacks a token's key id |
| Routed services | api-gateway proxy | Boot `RestClient` (`spring.http.clients.*`) | Request thread, every proxied request |
| Redis (rate limiter) | api-gateway `RateLimitingFilter` | Lettuce | Request thread, every request |
| Object storage (S3/MinIO) | ems-common `StorageService`, document-service `LetterPdfStore`, claim and employee services | AWS SDK v2 `S3Client` + Apache HTTP client | Request threads (head/delete on confirm, delete) and the letter render worker |
| SMTP relay | notification-service `TemplatedMailer` and the five `*NotificationDelivery` pollers | `JavaMailSender` behind `GuardedMailSender` | Rabbit listener threads and the scheduler thread |
| AI provider (Anthropic) | document-service `AnthropicDraftGenerator` | Anthropic Java SDK (OkHttp) | The generation worker, one job at a time; never a request thread |
| RabbitMQ | every outbox poller (ems-common `OutboxPoller`) | Spring AMQP `RabbitTemplate` | The scheduler thread |

Presigned URLs are computed locally and make no call. No synchronous call between services was
added for this item, and none exists to put a breaker on: services talk through the broker.

## Budgets

| Boundary | Connect | Read / per attempt | Whole call | Retries | Concurrency cap | On failure |
|---|---|---|---|---|---|---|
| JWK Set | 500ms | 500ms | ~1s per fetch | none | one fetch at a time (Nimbus cache); refetch at most every 30s | **503** `auth_unavailable`, `Retry-After: 5` |
| Routed service | 2s (`GATEWAY_CONNECT_TIMEOUT`) | 30s (`GATEWAY_READ_TIMEOUT`) | same | none | Tomcat request threads (200) | **504** `upstream_timeout` / **502** `upstream_unavailable` |
| Redis | 500ms (`REDIS_CONNECT_TIMEOUT`) | 500ms (`REDIS_TIMEOUT`) | same | none | Lettuce's single shared connection | rate limiting skipped (fails open, as before) |
| Object storage | 2s | 5s socket, 5s attempt | **10s** | 1, full jitter, inside the 10s | **20** pooled connections; a caller waits at most 1s for one | **503** `storage_unavailable`; workers retry with backoff |
| SMTP | 5s | 5s read, 5s write | ~15s worst case | none in the client | **4** sends at once, 500ms wait for a slot | breaker `smtp`; delivery stays pending |
| AI provider | — | — | **60s** (`ems.letters.generation.timeout`) | none in the client (`maxRetries(0)`) | 1 per instance (sequential worker) | breaker `ai-provider`; job retries, then `GENERATION_FAILED` |
| RabbitMQ publish | **5s** (`spring.rabbitmq.connection-timeout`) | handshake (~5s seen in tests) | ~5–10s | none in the template | 1 connection attempt per outbox pass | row backs off, stays pending |

Storage settings are `ems.storage.http.*` (`StorageProperties.Http`); SMTP limits are
`spring.mail.properties.mail.smtp.*` plus `ems.mail.resilience.*`; AI limits are
`ems.letters.generation.*` and `ems.letters.generation.ai.circuit.*`.

### Gateway

- **Downstream timeouts** are Boot's shared HTTP client settings, which Spring Cloud Gateway
  (server-webmvc) uses for its proxy: `spring.http.clients.connect-timeout` and
  `read-timeout`. Before this item neither was set, so a service that accepted a connection and
  went silent held a gateway thread indefinitely. 30s is generous because nothing EMS serves
  through the gateway is long-running: files move through signed storage URLs, and letter
  drafting and PDF rendering are queued jobs the browser polls.
- **The gateway never retries** a proxied request. A 504 means the service may or may not have
  acted; the message says to check before resubmitting. Submissions are not blindly replayed.
- **Tokens fail closed.** `AuthenticationFilter` distinguishes:
  - bad token (signature, expiry, malformed, unknown key id once keys are in hand): **401**,
    as before;
  - key set not available (fetch failed or timed out, or the last fetch failed and the next is
    held back by the 30s refetch floor): **503** `auth_unavailable`. The request is not
    forwarded. A client should retry rather than sign the user out.

  The cached-key rules are unchanged: keys are cached for 5 minutes, an unknown key id triggers
  one refetch, refetches are at most every 30s (`app.security.jwt.refresh-min-interval`, made
  configurable for tests). There is no outage-tolerant mode: an expired cache with
  identity-service down means 503s, not stale keys.

### Object storage

`StorageAutoConfiguration` now builds the `S3Client` on an explicit Apache HTTP client:
connect, socket and pool-wait timeouts, a 20-connection pool, a 5s attempt timeout, and a 10s
overall timeout that includes the SDK's retry and its backoff. The retry is the SDK's standard
mode (full jitter), capped at one. Every operation EMS issues is safe to repeat: head, get and
delete are idempotent, and writes are create-only (`If-None-Match: *`), so a retried write that
had already landed gets a 412 and `LetterPdfStore` verifies the existing object instead of
storing a second one.

A request that hits the deadline gets **503** `storage_unavailable` from
`StorageExceptionAdvice` (ems-common, registered with storage), instead of the generic 500 it
used to fall through to. Nothing was stored or changed; the client may retry.

### SMTP: `GuardedMailSender`

All mail goes through one component in notification-service:

- **Bulkhead `smtp`**: at most 4 sends in flight; a fifth waits up to 500ms, then gets
  `BulkheadFullException`. Senders share the Rabbit listener threads and the scheduler thread
  the outbox poller also runs on, so a relay that has gone slow can tie up only four of them.
- **Circuit breaker `smtp`**: count-based window of 10, judged after 5 sends, opens at 50%
  failures, refuses sends for 30s, then lets 2 trial sends decide. Message problems
  (`MailParseException`, `MailPreparationException`) do not count; they say nothing about the
  relay.
- **No retry in the client.** The callers already have bounded recovery (below).

### AI provider

`AnthropicDraftGenerator` wraps the SDK call in circuit breaker `ai-provider`: count-based
window of 10, judged after 4 calls, opens at 50%, stays open 60s, one trial call. Only failures
that say the provider is unwell count: `timeout`, `provider_unreachable`, `provider_error`
(HTTP errors other than auth), `provider_failure`. A rejected key, a refusal, a rejected
request or an invalid draft mean the provider answered, so they count as successes for the
breaker; they are non-retryable or validation failures in the job as before.

While open, an attempt fails at once with `provider_circuit_open` (retryable), so the worker
does not spend 60s per job waiting on a provider that is known to be down.

### Broker

- `spring.rabbitmq.connection-timeout` defaults to 5s (ems-common
  `MessagingDefaultsEnvironmentPostProcessor`; Spring AMQP's default is 60s).
- `OutboxPoller` stops a pass at the first row whose publish could not open a connection
  (`AmqpConnectException` for refused or unroutable, `AmqpTimeoutException` for a broker that
  accepts TCP and never completes the handshake, `AmqpIOException` for a connection accepted
  and then reset, which is how a stopped broker looks behind Docker's port mapping or a load
  balancer). That row backs off; the rest of the claimed
  batch is left untouched, attempts unchanged, for the next pass. Before this, a broker that
  dropped packets cost a full timeout per row, 100 rows per pass, on the shared scheduler
  thread.
- Outbox backoff now has jitter: each wait is shortened by up to 20% at random
  (`ems.outbox.backoff-jitter`), so rows that failed together do not all come due together
  when the broker returns. The ceiling (5 min) and `max-attempts` (10) are unchanged.
- A row that backed off only because the broker was unreachable is made due again as soon as
  that instance publishes successfully, or, with nothing due, finds that a connection opens
  (one check per pass, the same cost as before). Before this, the oldest rows of an outage
  waited out up to 32 s of further backoff after the broker returned: the load test's
  approval-to-notice p95 was 33 s after a 32 s broker stop (docs/performance.md on
  `chore/load-test`). Rows that failed for another reason keep their backoff, and attempts
  and exhaustion are unchanged. The poller remembers these rows in memory (at most 10,000);
  after a restart they wait out their backoff as before.

## Retry layers, and why they do not multiply

Only one layer retries any given failure; the others fail fast or do not retry.

| Path | Client retry | Breaker | Job / poller retry | Broker retry | Worst case per item |
|---|---|---|---|---|---|
| Outbox publish | none | — | 10 attempts, 2s·2ⁿ capped 5 min, jitter | — | 10 publish attempts; **1 connection attempt per pass per instance** during an outage |
| Event → email (identity events) | none | `smtp` | — | 3 deliveries (1s, 2s), then parked | 3 SMTP attempts; 0 while the breaker is open |
| Leave/claim/timesheet/recruitment/event notification | none | `smtp` | persisted, `min(300, 2·2^min(n,7))`s, no limit | — | one SMTP attempt per backoff step; 0 while open |
| Letter draft (AI) | none (`maxRetries(0)`) | `ai-provider` | 3 attempts, 30s × attempt | — | 3 provider calls per job; 0 while open |
| Letter PDF (storage) | 1 (SDK, inside 10s) | — | render job attempts with backoff | — | 2 × render attempts storage calls, each ≤ 10s |
| Proxied request | none | — | — | — | 1 |
| JWK Set fetch | none | — | — | — | 1 per 30s |

Listener retries happen in-process (the retry interceptor) and stop at 3 deliveries; the outbox
poller does not use a `RabbitTemplate` retry; the leave workflow's saga steps are their own
commands and polls (item 30) and do not wrap any of these calls.

## Failure states and recovery

| Failure | State left behind | Recovery |
|---|---|---|
| Broker down | Outbox rows pending, `next_attempt_at` in the future; `ems_outbox_oldest_age_seconds` grows | Automatic when the broker returns. Rows past `max-attempts` show in `ems_outbox_exhausted`; reset `attempts` for them by hand (observability.md runbook). |
| SMTP down / breaker open (delivery pollers) | Delivery row unsent, `attempts` and `last_error` (e.g. `CallNotPermittedException`) recorded | Automatic: the poller retries after its backoff and marks the row sent only after a send succeeds. The `Message-ID` is fixed per delivery, so a send repeated after an ambiguous SMTP failure is recognisable as one message. |
| SMTP down / breaker open (identity events: verification, reset, welcome) | Message in `notification.parked` after 3 deliveries | Replay the parked messages once the relay is back (observability.md). The consumer is idempotent (`@IdempotentConsumer`), so a replay sends one email per event. |
| AI provider slow, down or breaker open | Job requeued with backoff; after 3 attempts the job is `FAILED` and the request `GENERATION_FAILED` with `last_error` `timeout:` / `provider_*:` / `provider_circuit_open:` | HR generates again (AI, or the template generator, which needs no provider). A result arriving for a job that lost its lease or a request that changed is discarded (compare-and-set on status and version), so there is never a second draft from one job. |
| Storage slow or down (request) | Nothing changed | Client retries after the 503 `storage_unavailable`. |
| Storage slow or down (PDF render) | Render job requeued, then failed after its attempts | Issue again; the create-only write plus hash check means an object an earlier attempt stored is reused, not duplicated. |
| identity-service down | Cached keys keep working until they expire; then 503 `auth_unavailable` | Automatic once a fetch succeeds (at most 30s after the last attempt). |

## Metrics

Resilience4j's Micrometer binder publishes, tagged `name="smtp"` or `name="ai-provider"`
(fixed names, no user or event ids):

| Metric (Prometheus) | Meaning |
|---|---|
| `resilience4j_circuitbreaker_state{state}` | 1 for the current state (`closed`, `open`, `half_open`, …) |
| `resilience4j_circuitbreaker_calls_seconds_count{kind}` | Calls by `successful`, `failed`, `ignored` |
| `resilience4j_circuitbreaker_not_permitted_calls_total` | Calls refused while open |
| `resilience4j_circuitbreaker_failure_rate` | Failure rate in the window, -1 until judged |
| `resilience4j_bulkhead_available_concurrent_calls` | Free SMTP slots (`name="smtp"`) |

Timeouts show up as:

- `http_server_requests_seconds_count{application="api-gateway",status=~"502|503|504"}`;
- `ems_outbox_publish_total{result="failed"}` and the outbox gauges from item 48;
- letter job `last_error` codes, and document-service's job failure metrics.

Suggested alerts (not added to `observability/prometheus/alerts.yml`, which is outside this
item's files):

```promql
# A breaker has been open for 5 minutes
max by (application, name) (resilience4j_circuitbreaker_state{state="open"}) == 1
# The gateway is turning requests away because keys cannot be fetched
sum(rate(http_server_requests_seconds_count{application="api-gateway",status="503"}[5m])) > 0
```

## Dependency and compatibility

- **Resilience4j 2.3.0**: `resilience4j-circuitbreaker`, `resilience4j-bulkhead` and
  `resilience4j-micrometer`, in notification-service and document-service only. The version
  comes from the Spring Cloud 2025.1.3 BOM the build already imports, so nothing is pinned by
  hand. Only the core modules are used, programmatically: they depend on Java 17+ and
  Micrometer, not on Spring, so they fit Spring Boot 4 / Spring 7 without the
  `resilience4j-spring-boot*` starter, AOP or annotations. Resilience4j's retry module is not
  used anywhere (see the retry table).
- **`software.amazon.awssdk:apache-client` 2.25.16**, in ems-common at compile scope. It was
  already on the runtime classpath (the S3 SDK's default HTTP client); declaring it lets
  `StorageAutoConfiguration` set its timeouts and pool size.
- No other new dependencies. JWKS timeouts use Nimbus's own retriever; gateway and Redis
  timeouts are configuration.

## Verification

| Check | Test | Result |
|---|---|---|
| Unfetchable key set fails closed within the JWKS timeouts and nothing is forwarded; refetch floor keeps it 503, not 401; bad, forged and unknown-key tokens stay 401 with keys available or not | `api-gateway` `GatewayResilienceTest` (1, 2) | Pass |
| 40 parallel requests to a service that answers after 3s all get 504 `upstream_timeout` within 2.5s (read timeout 1s), while another route answers in under 500ms | `GatewayResilienceTest` (3) | Pass |
| A route whose service is not listening returns 502 `upstream_unavailable` | `GatewayResilienceTest` (4) | Pass |
| One storage call to a store that answers after 5s fails within its 1.5s budget; 30 concurrent callers on platform threads are all released within the budget and at most 9 requests reach the store (3 connections) | `ems-common` `StorageTimeoutTest` | Pass, 3 consecutive runs |
| Broker refused: 3 passes over 100 pending rows make 3 publish attempts; 97 rows untouched | `ems-common` `OutboxBrokerOutageTest` | Pass |
| Broker accepts TCP and never answers: one pass makes one attempt, not 100 | `OutboxBrokerOutageTest` | Pass (failed before the `AmqpTimeoutException` case was added: about 5s per row) |
| Jittered backoff stays under the 5 min ceiling and spreads rows | `OutboxBrokerOutageTest` | Pass |
| Broker accepts and resets the connection (a port proxy in front of a stopped broker): 3 passes make 3 attempts, 97 rows untouched | `OutboxBrokerOutageTest` | Pass (before `AmqpIOException` counted as unreachable, every claimed row was attempted and backed off) |
| Real PostgreSQL and RabbitMQ, `rabbitmqctl stop_app`, backoff 60 s: a lone backed-off row is published on the second pass after the broker returns, with no attempts spent while it was down; rows backed off during an outage follow the first successful publish; a row that failed for another reason keeps its backoff; two pollers publish 250 rows exactly once across an outage | `ems-common` `OutboxRecoveryIntegrationTest` | Pass |
| A silent SMTP relay: each send fails within the JavaMail timeouts; after 5 the breaker opens, sends are refused in under 100ms with no new connection; state and not-permitted metrics recorded | `notification-service` `GuardedMailSenderTest` | Pass |
| Breaker recovers after the wait once trial sends succeed; message errors never open it; bulkhead turns a third concurrent send away fast without counting against the relay | `GuardedMailSenderTest` | Pass |
| With the breaker open a leave notification stays pending without a relay call; after recovery it is sent exactly once and marked sent | `LeaveNotificationDeliveryTest` | Pass |
| A slow AI provider (4s, budget 1.5s): four timeouts open the breaker; the next job fails `provider_circuit_open` in under 1s with no provider call; after the wait HR retries and gets exactly one draft, breaker closed | `document-service` `LetterGenerationIntegrationTest` | Pass (all 8 tests in the class) |
| Full backend build | `mvn clean verify` (Testcontainers, Ryuk off) | Pass: 13 modules, 338 tests, 0 failures, 0 errors, 12 skipped |

### Not exercised

- A real SMTP relay, a real Anthropic endpoint and real S3: all were local stubs (the stubs
  reproduce the slow, silent and refusing behaviours the limits are for).
- A broker behind a network that drops packets: the silent-socket test covers the
  handshake path, not a TCP connect that never completes; that path is bounded by the 5s
  `connection-timeout`, which was not measured.
- Gateway behaviour with all 200 Tomcat threads busy: the test shows slow calls are released
  at the read timeout and other routes stay responsive, not saturation.
- The suggested alerts above were not added or fired.
