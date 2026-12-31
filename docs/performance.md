# Performance and failure limits

What the load tests measure, how to recreate them, the budgets they are judged against, and
what the runs showed. The harness is in `load-tests/`.

The setup, dataset, traffic and budgets below were written down before the first run.
Results are in [Results](#results).

**Scope of the claim.** Every component runs on one laptop, so these numbers describe that
setup only. They are not a production capacity or SLA, and they must not be extrapolated to
one. What a run on this machine can show:
- where the first bottleneck sits;
- whether the system stays correct under concurrency and broker or worker failures;
- whether the budgets hold for this load.

## Recreating the workload

```bash
mvn -B -DskipTests package \
  -pl identity-service,org-service,employee-service,leave-service,notification-service,engagement-service,api-gateway -am
load-tests/run.sh                 # about 30 minutes; --keep leaves the stack up, --no-disruption skips step 5
```

**Prerequisites:**
- Docker, Java 21 and Python 3.
- About 3.5 GiB of free memory.
- The pinned k6 image `grafana/k6:2.4.0`, which `run.sh` pulls on first use (36 MB).

**What `run.sh` does:**
1. **Stack.** It starts a disposable `ems-load` compose project (PostgreSQL 17, RabbitMQ 4,
   Redis 7, MinIO, MailHog): its own container names, loopback ports 41025–49000, tmpfs storage.
   It then starts seven services from their packaged jars (`load-tests/stack.sh`).
   It never touches the development stack (`docker-compose.yml`) or the e2e stack. The seed and
   the checks refuse to run against a PostgreSQL server without the `ems_load_guard` database.
2. **Seed.** `load-tests/seed.py` creates the dataset (below) through the public API.
3. **Login run** (k6, `RUN=login`).
4. **Baseline run** (k6, `RUN=mixed LABEL=baseline`). Then `load-tests/checks.py` waits for the
   backlog to drain and checks the invariants.
5. **Disruption run** (`LABEL=disruption`): the same load, with a broker stop and a worker kill.
   Then the checks again.
6. **Report.** `load-tests/report.py` writes `report.md` and `report.json`. The stack is torn
   down, which discards every row.

Each session's raw and processed results are kept in `load-tests/results/<UTC time>/`:

| File | Content |
|---|---|
| `raw-*.csv.gz` | Every k6 sample: each request with its name, kind, status and timings |
| `summary-*.json` | k6's end-of-test summaries |
| `samples.jsonl` | The sampler's readings, every 5 s |
| `events.jsonl` | Phase and disruption timestamps |
| `checks-*.json` | Invariants and stored-timestamp latencies |
| `environment.json` | Commit, host, JVM options, profile |

The reference session that the results below quote is committed. Later sessions stay local
(`load-tests/results/` is gitignored).

## Environment

| | |
|---|---|
| Host | Intel Core i3-1115G4 (2 cores, 4 threads), 7.6 GiB RAM, Linux. The same machine runs the load generator, every store and every service. |
| Services and replicas | One replica each of identity, org, employee, leave, notification, engagement and api-gateway. Timesheet, claim, recruitment and document services are not started: the scenarios do not reach them, and the machine cannot hold eleven JVMs next to the stores. |
| JVM | `-Xms128m -Xmx256m -XX:ActiveProcessorCount=1`, full JIT. Production gives each container 1 CPU and 768 MiB with `MaxRAMPercentage=75` (about 576 MiB of heap). The CPU count matches production; the heap is less than half of it. |
| Profile | `development`, as in the e2e stack: generated JWT keys, MailHog. Tracing sampling 0: there is no collector, and exporting into nothing would cost CPU that production spends on a working exporter. |
| Gateway | Rate limiter **on**, with its Redis (production behaviour). See "Clients and rate limits". |
| PostgreSQL | Default durability (`fsync`, `synchronous_commit` on), on tmpfs, so disk latency is not part of the result. `max_connections=200`, `shared_buffers=128MB`, `log_lock_waits=on`. |
| RabbitMQ | One node, durable queues on tmpfs. |

## Dataset

The dataset is deliberately small: it measures concurrency on a fresh database, not large tables.
- One department.
- 1 SYSTEM_ADMIN and 1 HR_MANAGER.
- 5 managers (DEPARTMENT_HEAD), each the reporting manager of 8 employees: 40 employees.
- 2 "overdraw" employees with a 3-day entitlement.
- One ANNUAL leave type. Every employee gets a 60-day entitlement for the next calendar year,
  the "load year": dates in the current year can run out, and the sessions were run in late
  December.

Each account's password is generated per session and stored only in `load-tests/.state/seed.json`
(gitignored, mode 600).

## Traffic

Every request goes to the gateway, the way the frontend's BFF calls it. Browser-side BFF work is
not included.

### Login run

- Logins at a constant **2 per second for 2 minutes**, cycling over all 47 accounts, each from a
  new client address.
- One **rate-limit probe**: a single client sends 60 requests at once. Its 429s are counted as
  `expected_429`.

### Mixed runs: 25 concurrent active users

| Users | Behaviour |
|---|---|
| 20 employees | Four of each manager's reports. Each signs in once, then repeats one action every 3–6 s: dashboard 30 %, balances 20 %, own requests 15 %, notification list 10 %, unread count 15 %, submit a one-day leave request 10 % (the next working day in its own range: January onwards in the baseline run, July onwards in the disruption run). |
| 5 managers | Each reads its inbox every 3–5 s and decides up to three pending requests: approve 70 %, reject 15 %, double approval 15 % (the same request approved twice at once, with two keys and one version). It then reads up to four started workflows until they are terminal, as the UI does. |
| Overdraw burst | Once per run, a minute in: one overdraw employee submits 8 requests at once against its 3-day balance. Exactly 3 may be accepted. |

**Ramp:** 0 to 25 users over 2 minutes. **Steady:** 8 minutes. **Ramp-down:** 30 seconds.

### Disruption run

The same traffic, plus two bounded disruptions:
- **Broker:** 240 s in, RabbitMQ stops for 30 s (`rabbitmqctl stop_app`). Connections close;
  durable queues and their messages are kept.
- **Worker:** 420 s in, notification-service is killed with SIGKILL. It stays down for 30 s, then
  restarts.

Requests that fail during these windows are reported, not judged against the error budget.

## Clients and rate limits

The gateway allows **50 requests a minute per client address**, counted in Redis and keyed on
the first `X-Forwarded-For` entry (`RateLimitingFilter`). The limit stays on.

**Modelling clients.** Each virtual user is one client, with its own address in
`X-Forwarded-For`, and stays under the limit (about 15–35 requests a minute). This matches
production, where the load balancer sets that header per browser.

**Assumption to recheck.** Production browsers reach the gateway through the frontend's BFF. If
the BFF does not forward the browser's address, all users share one budget, and 50 requests a
minute would throttle a whole organisation. The e2e stack turns the limiter off for exactly this
reason. The load test models the intended design (one budget per client). Whether production
gets that design is for the deployment to confirm.

**Expected answers.** Every 429 is counted separately. The probe's are expected; any other is an
unexpected error. The same goes for 409:
- the losing request of a double approval gets a 409, which is correct;
- so do the overdraw submissions beyond the balance.

Both count as `expected_409`. Any other 409 is an error.

## Budgets

Agreed before the first run. They are the card's suggested starting targets, kept unchanged.

| Measure | Budget | Why |
|---|---|---|
| Ordinary reads (dashboard, balances, lists, inbox, workflow), p95 | < 500 ms | Pages make several of these. Above half a second each, a page stops feeling immediate. |
| Synchronous mutations (submit, approve start, reject), p95 | < 1 s | One click with a spinner. Approval returns 202 before its workflow runs. |
| Login, p95 | < 1 s | bcrypt is slow on purpose; it must stay far below the BFF's timeouts. |
| Unexpected errors | < 1 % | Everything that is not 2xx and not an expected 409 or 429. |
| Approval workflow completion, p95 | < 10 s | From the accepted approval (workflow created) to request APPROVED. Measured from stored timestamps, not from client polling. |
| Approval to the employee's in-app notice, p95 | < 10 s | Workflow created → `user_notification.created_at` of `leave.approved:<requestId>`. |
| Backlog drained after the load stops | < 120 s | No unsent outbox row, no queued message, no unfinished workflow. |
| Invariants | 0 violations | No negative balance; reservation state matching request state; exactly one debit per approved request and none net for others; at most one decision per request; nothing stuck; exactly one approval notice per approved request. |

**What 25 users means.** 25 concurrent active users is about an organisation of 250–500 people
at a busy moment. That is the scale the product decisions assume (one HR team, manager review).
Accepted async requests are not completed workflows: the workflow and notice budgets measure
completion, not the 202.

## What is observed

`load-tests/sampler.py` takes a reading every 5 s.

**Per service** (private management port, `/actuator/prometheus`, and `/proc`):
- CPU as a share of one core, resident memory, heap and threads;
- Tomcat busy threads;
- Hikari active, pending and max, and the longest connection acquire;
- outbox pending and oldest age, exhausted rows;
- listener failures (retries) and parked messages;
- active and overdue leave workflows;
- GC pause time.

**Infrastructure:**
- PostgreSQL connections by state, ungranted locks, the longest lock wait, deadlocks;
- RabbitMQ ready and unacked messages per queue (the queue lag);
- container CPU and memory;
- host load and free memory.

**Per request** (k6 raw output): every response time, its status, and whether it was expected.

## Results

Two full sessions on 2026-12-31, both committed with their raw results. Each has a
`report.md` with every endpoint, service and phase.

| Session | Code | Notes |
|---|---|---|
| [`20261231T043152Z`](../load-tests/results/20261231T043152Z/report.md) | development `7f61d5f` with this harness | Hikari pools as they were: max 100, min idle 30 |
| [`20261231T045918Z`](../load-tests/results/20261231T045918Z/report.md) | the same, plus the pool tuning below | **The reference session**, quoted here |

### Budgets (reference session)

| Budget | Login run | Baseline | Disruption |
|---|---|---|---|
| Reads p95 < 500 ms | – | **pass**: 18 ms | **pass**: 21 ms |
| Mutations p95 < 1 s | – | **pass**: 30 ms | **pass**: 21 ms |
| Login p95 < 1 s | **pass**: 120 ms | (26 sign-ins, 125 ms) | (26 sign-ins, 112 ms) |
| Unexpected errors < 1 % | **pass**: 0 % | **pass**: 0 of 3,863 | **pass** outside the windows: 0 %. Inside them, 47 of 802 (all 502, see below) |
| Approval workflow p95 < 10 s | – | **pass**: 3.0 s (n=200) | **pass**: 3.0 s (n=227) |
| Approval to notice p95 < 10 s | – | **pass**: 4.9 s | **FAIL**: 33.0 s, max 48.5 s (see corrective action 1) |
| Backlog drained < 120 s | – | **pass**: 5 s | **pass**: 5 s |
| Invariants | – | **pass**: 0 violations | **pass**: 0 violations |

**Invariants checked after each mixed run.** All of these were zero:
- negative balances (42 entitlements);
- reservations not matching their request;
- approved requests without exactly one debit, or non-approved requests with a net debit;
- duplicate decisions;
- requests with more than one approval workflow;
- requests stuck in progress or unfinished workflows;
- exhausted outbox rows or parked messages;
- approved requests without a notice, or with two.

The races behaved as designed:
- **Double approvals:** 37 in the baseline and 40 in the disruption run. Each ended as one 202
  and one 409.
- **Overdraw bursts:** both accepted exactly 3 of 8, and `min_available_days` was 0, not negative.

**Rate limiter.** The probe got 10 × 429 above 50 requests a minute. No other 429 occurred:
modelling distinct clients kept every user inside its own budget.

### What limits latency: polling, not load

At 25 concurrent users the system is close to idle:
- in the baseline, each service used at most 19 % of a core (leave) and on average under 6 %;
  the one higher reading, 211 %, is notification-service starting up again after its kill;
- heaps peaked under 90 MiB of 256;
- PostgreSQL had at most 2 active connections, with no lock waits and no deadlocks;
- RabbitMQ queues stayed empty outside the disruptions.

Latency comes from the polling intervals:

- **Approval workflow, 2.3–3.0 s.** The steps are DEBIT, CALENDAR and FINALIZE. Each one is
  picked up either through an outbox command (outbox poll every 2 s) or by the leave
  workflow's recovery poller (every 1 s).
- **Notice, 3.9–5.1 s.** `leave.approved` waits one more outbox poll, then goes through the
  notification consumer.

Load would have to grow by an order of magnitude before it shows in these numbers. Faster
completion means shorter intervals, a cost/latency choice that the budgets do not require
today.

**Capacity was not established.** This laptop could not drive load to a breaking point: the
load generator, every store and every service share 2 cores, and only 40 employee accounts
model distinct clients. 25 users met every budget with large headroom. That is all these runs
show. A step-up run (50, 100, 200 users) on staging-sized infrastructure is what would find the
first bottleneck.

### Disruption and recovery (reference session)

**Broker stopped for 32 s** (+240 s to +272 s):
- API calls kept working: submissions, approvals and reads.
- Outbox rows accumulated: leave-service had up to 113 unsent.
- Approval workflows were **not** delayed: p95 3.0 s. The recovery poller advances the steps
  from the database, independently of the broker.
- Most rows were published within 10 s of the broker returning. The oldest waited until about
  32 s after it (outbox age peaked at 59 s), which is corrective action 1.

**Notification worker killed for 47 s** (+422 s, ready again at +469 s):
- Its queue grew to 161 messages and drained within 10 s of the restart.
- Redelivery created no duplicate notice and lost none.
- The 47 errors inside the disruption windows were all 502s from `/api/notifications/me` and
  `/unread-count`. This service is also the notification API, and the load stack runs one
  replica. Production runs two behind a PodDisruptionBudget, so one lost pod does not take the
  API down.

**After both:** every workflow finished APPROVED (227 of 227, none compensated), every
approved request had exactly one notice, and the backlog was empty 5 s after the load stopped.

### Tuning made in this change: connection pools

**Evidence** (session `20261231T043152Z`):
- identity, org, employee, leave and notification each set Hikari to `maximum-pool-size: 100`
  and `minimum-idle: 30` in their development, staging and production profiles;
- engagement used the default of 10;
- the seven services held **163 PostgreSQL connections**, of which **at most 2 were ever
  active**.

**Why it mattered for production.** With 2 replicas, those five services alone hold 300 idle
connections, more during a rolling update, and could grow to 1,000. The production cluster
allows `max_connections` 500 (`deploy/platform/postgres/cluster/base/cluster.yaml`), and
`deploy/k8s/README.md` sizes it at 10 per replica per service.

**Change:** `maximum-pool-size: 10`, `minimum-idle: 2` in those 15 profile files.

**Result** (reference session):
- 28–31 connections in total;
- Hikari pending always 0, longest acquire 41 ms;
- every budget and invariant as before.

No application logic changed. Five identity-service test classes run with the
`development` profile, so they use the new pool. All 14 of their tests pass:
`IdentityServiceApplicationTests`, `IdentityContractTest`, `JwtServiceRefreshClaimsTest`,
`VerificationKeyLocatorTest` and `RegistrationRolesTest`. The other test suites use the `test`
profile, which these settings do not touch.

### Corrective actions

1. **Notices after a broker outage (budget failed).** While the broker is down, the outbox
   poller fails one row per pass and backs that row off exponentially (2, 4, 8, 16, 32 s …).
   When the broker returns, those rows wait out their remaining backoff, up to about 30 s here.

   Proposed fix, in ems-common `OutboxPoller`, as a separate change: once a publish succeeds
   after failures, make the rows that failed for lack of a connection due again.

   Not done here because it is code outside this card's scope. Not tuned either: a lower
   `ems.outbox.backoff-max` makes the oldest row use up its 10 attempts during a longer outage,
   and an exhausted row needs a person to republish it.

2. **Rate limiting behind the BFF (to confirm).** The runs model one budget per client, as the
   gateway intends. Production must make sure each browser keeps its own address on the way
   through the frontend's BFF and the load balancer. Otherwise all users share one budget of 50
   requests a minute (see "Clients and rate limits").

3. **Capacity.** Repeat the mixed run as a step-up on staging (see above) before any capacity
   statement is made.

### Not covered

- TLS and the BFF hop.
- Two replicas per service.
- A production-sized dataset (large leave and notification tables).
- The services that were not started (timesheet, claim, recruitment, document).
- Disk-backed PostgreSQL.
- Long runs: leaks, pool churn, outbox growth over hours.

Each of these needs staging-like infrastructure.
