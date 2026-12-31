# Load test report — 20261231T045918Z

Commit `7f61d5fef447` (with uncommitted changes). Host: 11th Gen Intel(R) Core(TM) i3-1115G4 @ 3.00GHz, 4 logical CPUs, 7677 MiB (4350 MiB available at start). One replica of each of identity, org, employee, leave, notification, engagement, gateway. JVM: `-Xms128m -Xmx256m -XX:MaxMetaspaceSize=192m -Xss512k -XX:ActiveProcessorCount=1 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom`. k6 `grafana/k6:2.4.0`. Profile: ramp 2m, steady 8m.

This is one laptop running every component. The numbers describe this setup; they are not a production capacity or SLA (docs/performance.md).

## Budgets

| Budget | Limit | Run | Measured | Result |
|---|---|---|---|---|
| login, p95 | < 1000 ms | login | 119.8 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | login | 0.00 % | **pass** |
| ordinary reads, p95 | < 500 ms | mixed-baseline | 18.4 ms | **pass** |
| synchronous mutations, p95 | < 1000 ms | mixed-baseline | 29.6 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | mixed-baseline | 0.00 % | **pass** |
| approval workflow completion (accepted -> APPROVED), p95 | < 10000 ms | mixed-baseline | 2988.1 ms (n=200) | **pass** |
| approval accepted -> employee's in-app notice, p95 | < 10000 ms | mixed-baseline | 4895.4 ms (n=200) | **pass** |
| backlog drained after the load stops | < 120 s | mixed-baseline | 5.3 s | **pass** |
| invariants (balances, decisions, debits, notices, stuck work) | 0 violations | mixed-baseline | 0 | **pass** |
| ordinary reads, p95 | < 500 ms | mixed-disruption | 20.5 ms | **pass** |
| synchronous mutations, p95 | < 1000 ms | mixed-disruption | 20.5 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | mixed-disruption | 0.00 % | **pass** |
| approval workflow completion (accepted -> APPROVED), p95 | < 10000 ms | mixed-disruption | 2989.0 ms (n=227) | **pass** |
| approval accepted -> employee's in-app notice, p95 | < 10000 ms | mixed-disruption | 32990.6 ms (n=227) | **FAIL** |
| backlog drained after the load stops | < 120 s | mixed-disruption | 5.0 s | **pass** |
| invariants (balances, decisions, debits, notices, stuck work) | 0 violations | mixed-disruption | 0 | **pass** |
| errors inside the disruption windows [[240, 287], [422, 484]] s (reported, not judged) | – | mixed-disruption | 47 of 802: {'notifications 502': 19, 'unread-count 502': 28} | reported |

## Run `login`

301 requests, 2.5 per second on average; k6 exit 0 (99 = a k6 threshold failed). Expected 409s (races): 0; expected 429s (probe): 10; all 429s: 10; unexpected statuses: 0. Submissions accepted: 0; decisions: 0.

Checks: login 200 241/241; rate limiter answered 429 above 50/min for one client 1/1.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| login | login | 241 | 92.8 | 119.8 | 146.2 | 214.2 | 200×241 | 0 |
| limiter-probe | probe | 60 | 15.6 | 43.5 | 44.6 | 44.6 | 401×50, 429×10 | 0 |

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 1.4 / 4.0 | 387.1 | 84.7 | 61.0 | 0.0 / 10.0 | 0.0 | 9.5 | 0.0 / 0.0 | 0.01 | 0 |
| engagement | 1.6 / 9.8 | 345.2 | 72.0 | 49.0 | 0.0 / 10.0 | 0.0 | 11.6 | 0.0 / 0.0 | 0.01 | 0 |
| gateway | 3.8 / 10.2 | 307.6 | 73.0 | 50.0 | – / – | – | – | – / – | 0.02 | 0 |
| identity | 21.1 / 26.2 | 430.9 | 87.9 | 58.0 | 0.0 / 10.0 | 0.0 | 8.4 | 0.0 / 0.0 | 0.07 | 0 |
| leave | 1.4 / 2.4 | 354.1 | 71.2 | 55.0 | 0.0 / 10.0 | 0.0 | 12.6 | 0.0 / 0.0 | 0.01 | 0 |
| notification | 1.6 / 3.4 | 367.6 | 73.9 | 53.0 | 0.0 / 10.0 | 0.0 | 40.8 | 0.0 / 0.0 | 0.01 | 0 |
| org | 1.6 / 5.4 | 349.9 | 79.1 | 47.0 | 0.0 / 10.0 | 0.0 | 6.4 | 0.0 / 0.0 | 0.01 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 29, 'active_peak': 1, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 0, 'worst_queue': ('employee.parked', 0), 'unreachable_samples': 0}. Host: {'load1_peak': 3.94, 'mem_available_min_mib': 1710}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 7.38, 'mem_last': '258.6MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 102.9, 'mem_last': '119.3MiB'}, 'ems-load-redis': {'cpu_peak_pct': 5.06, 'mem_last': '2.73MiB'}}.

## Run `mixed-baseline`

3863 requests, 6.1 per second on average; k6 exit 0 (99 = a k6 threshold failed). Expected 409s (races): 42; expected 429s (probe): 0; all 429s: 0; unexpected statuses: 0. Submissions accepted: 242; decisions: 245.

Checks: login 200 26/26; overdraw burst: exactly 3 of 8 accepted 1/1; double approval: one 202, one 409 37/37.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| inbox | read | 759 | 11.6 | 18.7 | 33.5 | 61.8 | 200×759 | 0 |
| dashboard | read | 700 | 12.6 | 23.7 | 42.3 | 76.7 | 200×700 | 0 |
| balances | read | 487 | 7.82 | 15.0 | 24.5 | 42.6 | 200×487 | 0 |
| workflow | read | 400 | 5.47 | 12.6 | 19.6 | 23.0 | 200×400 | 0 |
| unread-count | read | 383 | 8.45 | 16.4 | 26.6 | 43.0 | 200×383 | 0 |
| my-requests | read | 349 | 6.69 | 12.6 | 20.9 | 76.2 | 200×349 | 0 |
| submit | mutation | 242 | 15.5 | 26.1 | 49.3 | 57.1 | 201×242 | 0 |
| notifications | read | 227 | 9.89 | 15.5 | 20.3 | 30.9 | 200×227 | 0 |
| approve | mutation | 163 | 9.62 | 21.3 | 37.4 | 150.8 | 202×163 | 0 |
| approve-race | mutation | 74 | 12.9 | 47.9 | 60.7 | 60.7 | 202×37, 409×37 | 0 |
| reject | mutation | 45 | 11.1 | 21.7 | 38.2 | 38.2 | 200×45 | 0 |
| login | login | 26 | 96.0 | 125.3 | 133.5 | 133.5 | 200×26 | 0 |
| overdraw | mutation | 8 | 72.6 | 105.7 | 105.7 | 105.7 | 201×3, 409×5 | 0 |

Client view of approvals (manager polls the workflow every 3-5 s, so this is coarse): p50 4105 ms, p95 4919 ms, max 5036 ms.

Stored timestamps: approval workflow p50 2324.7 / p95 2988.1 / max 3096.1 ms; approval to notice p50 3863.2 / p95 4895.4 / max 5094.6 ms. Run: {'approvals_started': 200, 'approved': 200, 'failed': 0}. Request states after the run: {'REJECTED': 45, 'APPROVED': 200}; workflows: {'APPROVED': 200}.

Invariants after draining: entitlements 42, negative_balances 0, min_available_days 0.0, reservation_mismatches 0, approved_without_one_debit 0, debit_without_approval_net 0, duplicate_decisions 0, approve_workflows_per_request_gt1 0, requests_in_progress 0, unfinished_workflows 0, outbox_exhausted {'identity_db': 0, 'org_db': 0, 'employee_db': 0, 'leave_db': 0, 'engagement_db': 0, 'notification_db': 0}, parked_messages {}, approved_requests 200, approved_without_notice 0, duplicate_notices 0.

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 0.9 / 4.4 | 396.5 | 85.4 | 54.0 | 0.0 / 10.0 | 0.0 | 2.8 | 0.0 / 0.0 | 0.04 | 0 |
| engagement | 3.0 / 10.4 | 369.3 | 73.7 | 47.0 | 1.0 / 10.0 | 0.0 | 11.6 | 0.0 / 0.0 | 0.08 | 0 |
| gateway | 4.9 / 16.4 | 328.5 | 74.4 | 53.0 | – / – | – | – | – / – | 0.15 | 0 |
| identity | 1.5 / 10.0 | 436.6 | 88.4 | 50.0 | 1.0 / 10.0 | 0.0 | 8.4 | 0.0 / 0.0 | 0.19 | 0 |
| leave | 5.4 / 18.6 | 390.1 | 74.2 | 62.0 | 0.0 / 10.0 | 0.0 | 37.9 | 14.0 / 2.0 | 0.27 | 0 |
| notification | 3.8 / 13.4 | 391.0 | 74.3 | 54.0 | 1.0 / 10.0 | 0.0 | 40.8 | 0.0 / 0.0 | 0.09 | 0 |
| org | 1.0 / 4.6 | 357.1 | 79.8 | 46.0 | 0.0 / 10.0 | 0.0 | 5.0 | 0.0 / 0.0 | 0.03 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 31, 'active_peak': 2, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 0, 'worst_queue': ('employee.parked', 0), 'unreachable_samples': 0}. Host: {'load1_peak': 3.68, 'mem_available_min_mib': 1530}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 13.73, 'mem_last': '275.3MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 109.3, 'mem_last': '124.6MiB'}, 'ems-load-redis': {'cpu_peak_pct': 7.02, 'mem_last': '1.781MiB'}}.

## Run `mixed-disruption`

3947 requests, 6.2 per second on average; k6 exit 99 (99 = a k6 threshold failed). Expected 409s (races): 44; expected 429s (probe): 0; all 429s: 0; unexpected statuses: 47. Submissions accepted: 250; decisions: 253.

Checks: login 200 26/26; overdraw burst: exactly 3 of 8 accepted 1/1; double approval: one 202, one 409 39/39.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| inbox | read | 748 | 16.9 | 25.8 | 52.8 | 198.5 | 200×748 | 0 |
| dashboard | read | 745 | 9.95 | 15.9 | 25.5 | 36.0 | 200×745 | 0 |
| balances | read | 479 | 6.25 | 10.9 | 15.6 | 73.2 | 200×479 | 0 |
| workflow | read | 454 | 3.42 | 7.88 | 11.9 | 21.0 | 200×454 | 0 |
| unread-count | read | 368 | 7.16 | 15.0 | 51.9 | 751.6 | 200×340, 502×28 | 28 |
| my-requests | read | 334 | 5.57 | 9.68 | 15.1 | 182.0 | 200×334 | 0 |
| submit | mutation | 250 | 12.4 | 19.2 | 44.3 | 65.5 | 201×250 | 0 |
| notifications | read | 243 | 7.92 | 17.4 | 40.3 | 225.3 | 200×224, 502×19 | 19 |
| approve | mutation | 188 | 6.69 | 16.8 | 30.4 | 55.9 | 202×188 | 0 |
| approve-race | mutation | 78 | 8.63 | 23.5 | 26.8 | 26.8 | 202×39, 409×39 | 0 |
| login | login | 26 | 90.4 | 111.9 | 126.8 | 126.8 | 200×26 | 0 |
| reject | mutation | 26 | 8.49 | 20.1 | 23.1 | 23.1 | 200×26 | 0 |
| overdraw | mutation | 8 | 36.2 | 50.3 | 50.3 | 50.3 | 201×3, 409×5 | 0 |

Client view of approvals (manager polls the workflow every 3-5 s, so this is coarse): p50 3954 ms, p95 4919.5 ms, max 5031 ms.

Stored timestamps: approval workflow p50 2260.6 / p95 2989.0 / max 3162.4 ms; approval to notice p50 4009.7 / p95 32990.6 / max 48537.0 ms. Run: {'approvals_started': 227, 'approved': 227, 'failed': 0}. Request states after the run: {'REJECTED': 71, 'APPROVED': 427}; workflows: {'APPROVED': 427}.

Invariants after draining: entitlements 42, negative_balances 0, min_available_days 0.0, reservation_mismatches 0, approved_without_one_debit 0, debit_without_approval_net 0, duplicate_decisions 0, approve_workflows_per_request_gt1 0, requests_in_progress 0, unfinished_workflows 0, outbox_exhausted {'identity_db': 0, 'org_db': 0, 'employee_db': 0, 'leave_db': 0, 'engagement_db': 0, 'notification_db': 0}, parked_messages {}, approved_requests 427, approved_without_notice 0, duplicate_notices 0.

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 0.7 / 6.9 | 398.9 | 85.2 | 56.0 | 0.0 / 10.0 | 0.0 | 6.2 | 0.0 / 0.0 | 0.04 | 0 |
| engagement | 1.8 / 7.4 | 377.7 | 73.3 | 49.0 | 1.0 / 10.0 | 0.0 | 8.6 | 0.0 / 0.0 | 0.09 | 0 |
| gateway | 3.7 / 22.2 | 335.9 | 75.3 | 57.0 | – / – | – | – | – / – | 0.27 | 0 |
| identity | 1.2 / 6.2 | 436.7 | 82.5 | 53.0 | 0.0 / 10.0 | 0.0 | 4.6 | 0.0 / 0.0 | 0.03 | 0 |
| leave | 3.5 / 16.0 | 394.5 | 72.8 | 65.0 | 1.0 / 10.0 | 0.0 | 15.1 | 113.0 / 59.0 | 0.13 | 0 |
| notification | 8.5 / 211.0 | 394.5 | 73.8 | 59.0 | 3.0 / 10.0 | 0.0 | 30.9 | 0.0 / 0.0 | 0.19 | 0 |
| org | 0.7 / 7.8 | 367.6 | 79.8 | 45.0 | 0.0 / 10.0 | 0.0 | 3.6 | 0.0 / 0.0 | 0.04 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 28, 'active_peak': 2, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 231, 'worst_queue': ('notification.q', 161), 'unreachable_samples': 6}. Host: {'load1_peak': 2.93, 'mem_available_min_mib': 1510}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 13.02, 'mem_last': '216.6MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 105.61, 'mem_last': '130.1MiB'}, 'ems-load-redis': {'cpu_peak_pct': 5.8, 'mem_last': '3.406MiB'}}.

Timeline: +0 s mixed disruption; +240 s broker stop (rabbitmqctl stop_app: connections close, durable queues kept); +272 s broker start; +422 s notification worker killed (SIGKILL); +453 s notification worker starting; +469 s notification worker ready; +632 s k6 mixed-disruption finished (exit 99).

