# Load test report — 20261231T043152Z

Commit `7f61d5fef447` (with uncommitted changes). Host: 11th Gen Intel(R) Core(TM) i3-1115G4 @ 3.00GHz, 4 logical CPUs, 7677 MiB (5176 MiB available at start). One replica of each of identity, org, employee, leave, notification, engagement, gateway. JVM: `-Xms128m -Xmx256m -XX:MaxMetaspaceSize=192m -Xss512k -XX:ActiveProcessorCount=1 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom`. k6 `grafana/k6:2.4.0`. Profile: ramp 2m, steady 8m.

This is one laptop running every component. The numbers describe this setup; they are not a production capacity or SLA (docs/performance.md).

## Budgets

| Budget | Limit | Run | Measured | Result |
|---|---|---|---|---|
| login, p95 | < 1000 ms | login | 109.9 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | login | 0.00 % | **pass** |
| ordinary reads, p95 | < 500 ms | mixed-baseline | 19.2 ms | **pass** |
| synchronous mutations, p95 | < 1000 ms | mixed-baseline | 29.1 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | mixed-baseline | 0.00 % | **pass** |
| approval workflow completion (accepted -> APPROVED), p95 | < 10000 ms | mixed-baseline | 2979.8 ms (n=231) | **pass** |
| approval accepted -> employee's in-app notice, p95 | < 10000 ms | mixed-baseline | 4921.4 ms (n=231) | **pass** |
| backlog drained after the load stops | < 120 s | mixed-baseline | 5.0 s | **pass** |
| invariants (balances, decisions, debits, notices, stuck work) | 0 violations | mixed-baseline | 0 | **pass** |
| ordinary reads, p95 | < 500 ms | mixed-disruption | 20.9 ms | **pass** |
| synchronous mutations, p95 | < 1000 ms | mixed-disruption | 18.3 ms | **pass** |
| unexpected errors (not 409/429 that a race or the probe expects) | < 1 % | mixed-disruption | 0.00 % | **pass** |
| approval workflow completion (accepted -> APPROVED), p95 | < 10000 ms | mixed-disruption | 2955.3 ms (n=215) | **pass** |
| approval accepted -> employee's in-app notice, p95 | < 10000 ms | mixed-disruption | 31566.3 ms (n=215) | **FAIL** |
| backlog drained after the load stops | < 120 s | mixed-disruption | 5.1 s | **pass** |
| invariants (balances, decisions, debits, notices, stuck work) | 0 violations | mixed-disruption | 0 | **pass** |
| errors inside the disruption windows [[240, 288], [423, 481]] s (reported, not judged) | – | mixed-disruption | 43 of 736: {'unread-count 502': 29, 'notifications 502': 14} | reported |

## Run `login`

300 requests, 2.5 per second on average; k6 exit 0 (99 = a k6 threshold failed). Expected 409s (races): 0; expected 429s (probe): 10; all 429s: 10; unexpected statuses: 0. Submissions accepted: 0; decisions: 0.

Checks: login 200 240/240; rate limiter answered 429 above 50/min for one client 1/1.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| login | login | 240 | 92.4 | 109.9 | 138.5 | 198.1 | 200×240 | 0 |
| limiter-probe | probe | 60 | 4.81 | 15.8 | 17.9 | 17.9 | 401×50, 429×10 | 0 |

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 1.3 / 3.2 | 391.7 | 85.1 | 59.0 | 0.0 / 100.0 | 0.0 | 24.5 | 0.0 / 0.0 | 0.01 | 0 |
| engagement | 1.5 / 9.8 | 340.0 | 71.9 | 49.0 | 0.0 / 10.0 | 0.0 | 11.9 | 0.0 / 0.0 | 0.01 | 0 |
| gateway | 3.9 / 10.0 | 307.0 | 71.8 | 50.0 | – / – | – | – | – / – | 0.02 | 0 |
| identity | 20.9 / 28.0 | 429.0 | 90.0 | 57.0 | 0.0 / 100.0 | 0.0 | 6.7 | 0.0 / 0.0 | 0.03 | 0 |
| leave | 1.3 / 2.0 | 349.2 | 73.5 | 54.0 | 0.0 / 100.0 | 0.0 | 4.8 | 1.0 / 0.1 | 0.01 | 0 |
| notification | 1.7 / 3.2 | 369.1 | 75.1 | 53.0 | 0.0 / 100.0 | 0.0 | 11.9 | 0.0 / 0.0 | 0.01 | 0 |
| org | 1.5 / 2.8 | 362.9 | 80.5 | 47.0 | 0.0 / 100.0 | 0.0 | 4.3 | 0.0 / 0.0 | 0.01 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 161, 'active_peak': 1, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 0, 'worst_queue': ('employee.parked', 0), 'unreachable_samples': 0}. Host: {'load1_peak': 2.71, 'mem_available_min_mib': 1992}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 6.73, 'mem_last': '455.4MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 105.54, 'mem_last': '122.4MiB'}, 'ems-load-redis': {'cpu_peak_pct': 4.88, 'mem_last': '4.848MiB'}}.

## Run `mixed-baseline`

3951 requests, 6.2 per second on average; k6 exit 0 (99 = a k6 threshold failed). Expected 409s (races): 45; expected 429s (probe): 0; all 429s: 0; unexpected statuses: 0. Submissions accepted: 261; decisions: 264.

Checks: login 200 26/26; double approval: one 202, one 409 40/40; overdraw burst: exactly 3 of 8 accepted 1/1.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| inbox | read | 761 | 12.1 | 21.1 | 35.9 | 89.7 | 200×761 | 0 |
| dashboard | read | 715 | 12.4 | 23.1 | 49.8 | 83.8 | 200×715 | 0 |
| workflow | read | 462 | 5.42 | 12.2 | 18.1 | 22.5 | 200×462 | 0 |
| balances | read | 451 | 7.76 | 15.4 | 26.7 | 38.2 | 200×451 | 0 |
| my-requests | read | 382 | 6.72 | 13.2 | 24.7 | 48.2 | 200×382 | 0 |
| unread-count | read | 365 | 8.4 | 17.2 | 31.6 | 69.8 | 200×365 | 0 |
| submit | mutation | 261 | 15.1 | 27.6 | 47.3 | 56.9 | 201×261 | 0 |
| notifications | read | 216 | 9.51 | 19.0 | 24.4 | 28.1 | 200×216 | 0 |
| approve | mutation | 191 | 11.0 | 22.1 | 45.9 | 127.0 | 202×191 | 0 |
| approve-race | mutation | 80 | 11.7 | 24.3 | 81.5 | 81.5 | 202×40, 409×40 | 0 |
| reject | mutation | 33 | 10.7 | 22.3 | 31.2 | 31.2 | 200×33 | 0 |
| login | login | 26 | 91.2 | 126.8 | 140.9 | 140.9 | 200×26 | 0 |
| overdraw | mutation | 8 | 69.7 | 98.6 | 98.6 | 98.6 | 201×3, 409×5 | 0 |

Client view of approvals (manager polls the workflow every 3-5 s, so this is coarse): p50 4038 ms, p95 4925 ms, max 5026 ms.

Stored timestamps: approval workflow p50 2352.5 / p95 2979.8 / max 3049.8 ms; approval to notice p50 3770.3 / p95 4921.4 / max 5089.5 ms. Run: {'approvals_started': 231, 'approved': 231, 'failed': 0}. Request states after the run: {'REJECTED': 33, 'APPROVED': 231}; workflows: {'APPROVED': 231}.

Invariants after draining: entitlements 42, negative_balances 0, min_available_days 1.0, reservation_mismatches 0, approved_without_one_debit 0, debit_without_approval_net 0, duplicate_decisions 0, approve_workflows_per_request_gt1 0, requests_in_progress 0, unfinished_workflows 0, outbox_exhausted {'identity_db': 0, 'org_db': 0, 'employee_db': 0, 'leave_db': 0, 'engagement_db': 0, 'notification_db': 0}, parked_messages {}, approved_requests 231, approved_without_notice 0, duplicate_notices 0.

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 0.9 / 4.4 | 396.6 | 86.6 | 53.0 | 0.0 / 100.0 | 0.0 | 8.6 | 0.0 / 0.0 | 0.04 | 0 |
| engagement | 3.0 / 9.6 | 358.0 | 73.5 | 47.0 | 1.0 / 10.0 | 0.0 | 11.9 | 0.0 / 0.0 | 0.08 | 0 |
| gateway | 5.0 / 14.4 | 321.5 | 74.4 | 53.0 | – / – | – | – | – / – | 0.12 | 0 |
| identity | 1.6 / 12.0 | 436.2 | 89.2 | 50.0 | 1.0 / 100.0 | 0.0 | 6.7 | 0.0 / 0.0 | 0.52 | 0 |
| leave | 5.5 / 26.2 | 377.9 | 75.3 | 63.0 | 1.0 / 100.0 | 0.0 | 9.1 | 21.0 / 2.0 | 0.23 | 0 |
| notification | 4.0 / 11.8 | 384.1 | 75.5 | 53.0 | 1.0 / 100.0 | 0.0 | 8.5 | 0.0 / 0.0 | 0.14 | 0 |
| org | 1.0 / 7.8 | 365.6 | 81.2 | 45.0 | 0.0 / 100.0 | 0.0 | 4.3 | 0.0 / 0.0 | 0.04 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 161, 'active_peak': 2, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 0, 'worst_queue': ('employee.parked', 0), 'unreachable_samples': 0}. Host: {'load1_peak': 3.1, 'mem_available_min_mib': 1172}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 12.45, 'mem_last': '336.7MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 115.1, 'mem_last': '67.57MiB'}, 'ems-load-redis': {'cpu_peak_pct': 6.88, 'mem_last': '6.367MiB'}}.

## Run `mixed-disruption`

3911 requests, 6.2 per second on average; k6 exit 99 (99 = a k6 threshold failed). Expected 409s (races): 45; expected 429s (probe): 0; all 429s: 0; unexpected statuses: 43. Submissions accepted: 247; decisions: 250.

Checks: login 200 26/26; overdraw burst: exactly 3 of 8 accepted 1/1; double approval: one 202, one 409 40/40.

| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |
|---|---|---|---|---|---|---|---|---|
| inbox | read | 762 | 17.3 | 24.2 | 38.8 | 88.1 | 200×762 | 0 |
| dashboard | read | 728 | 9.86 | 14.9 | 26.5 | 46.8 | 200×728 | 0 |
| balances | read | 483 | 6.13 | 10.1 | 14.1 | 30.5 | 200×483 | 0 |
| workflow | read | 430 | 3.5 | 7.4 | 11.6 | 14.4 | 200×430 | 0 |
| unread-count | read | 380 | 6.99 | 12.9 | 26.7 | 206.7 | 200×351, 502×29 | 29 |
| my-requests | read | 320 | 5.62 | 7.79 | 10.9 | 15.1 | 200×320 | 0 |
| submit | mutation | 247 | 12.4 | 18.9 | 30.7 | 33.3 | 201×247 | 0 |
| notifications | read | 237 | 7.89 | 16.5 | 24.8 | 77.7 | 200×223, 502×14 | 14 |
| approve | mutation | 175 | 6.82 | 13.0 | 22.4 | 23.9 | 202×175 | 0 |
| approve-race | mutation | 80 | 7.9 | 16.4 | 22.7 | 22.7 | 202×40, 409×40 | 0 |
| reject | mutation | 35 | 7.25 | 21.7 | 27.7 | 27.7 | 200×35 | 0 |
| login | login | 26 | 90.5 | 119.1 | 120.9 | 120.9 | 200×26 | 0 |
| overdraw | mutation | 8 | 21.0 | 32.6 | 32.6 | 32.6 | 201×3, 409×5 | 0 |

Client view of approvals (manager polls the workflow every 3-5 s, so this is coarse): p50 4141 ms, p95 4935.3 ms, max 5024 ms.

Stored timestamps: approval workflow p50 2295.9 / p95 2955.3 / max 3021.1 ms; approval to notice p50 3898.9 / p95 31566.3 / max 57496.7 ms. Run: {'approvals_started': 215, 'approved': 215, 'failed': 0}. Request states after the run: {'REJECTED': 68, 'APPROVED': 446}; workflows: {'APPROVED': 446}.

Invariants after draining: entitlements 42, negative_balances 0, min_available_days 1.0, reservation_mismatches 0, approved_without_one_debit 0, debit_without_approval_net 0, duplicate_decisions 0, approve_workflows_per_request_gt1 0, requests_in_progress 0, unfinished_workflows 0, outbox_exhausted {'identity_db': 0, 'org_db': 0, 'employee_db': 0, 'leave_db': 0, 'engagement_db': 0, 'notification_db': 0}, parked_messages {}, approved_requests 446, approved_without_notice 0, duplicate_notices 0.

| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |
|---|---|---|---|---|---|---|---|---|---|---|
| employee | 0.7 / 6.2 | 243.9 | 86.2 | 55.0 | 0.0 / 100.0 | 0.0 | 5.8 | 0.0 / 0.0 | 0.04 | 0 |
| engagement | 1.9 / 7.6 | 356.5 | 74.1 | 49.0 | 0.0 / 10.0 | 0.0 | 10.8 | 0.0 / 0.0 | 0.09 | 0 |
| gateway | 3.8 / 21.0 | 320.0 | 74.0 | 54.0 | – / – | – | – | – / – | 0.33 | 0 |
| identity | 1.2 / 6.0 | 401.2 | 83.2 | 55.0 | 0.0 / 100.0 | 0.0 | 3.3 | 0.0 / 0.0 | 0.03 | 0 |
| leave | 3.2 / 8.2 | 361.0 | 74.3 | 66.0 | 1.0 / 100.0 | 0.0 | 6.9 | 80.0 / 59.6 | 0.12 | 0 |
| notification | 7.9 / 200.6 | 363.1 | 74.9 | 60.0 | 1.0 / 100.0 | 0.0 | 467.2 | 0.0 / 0.0 | 0.53 | 0 |
| org | 0.8 / 4.8 | 229.5 | 81.1 | 45.0 | 0.0 / 100.0 | 0.0 | 3.2 | 0.0 / 0.0 | 0.04 | 0 |

PostgreSQL: {'lock_waits_peak': 0, 'longest_lock_wait_s': 0.0, 'connections_peak': 163, 'active_peak': 1, 'deadlocks': 0}. RabbitMQ: {'depth_peak': 145, 'worst_queue': ('notification.q', 111), 'unreachable_samples': 6}. Host: {'load1_peak': 2.37, 'mem_available_min_mib': 1608}. Containers: {'ems-load-postgres': {'cpu_peak_pct': 13.79, 'mem_last': '338.2MiB'}, 'ems-load-rabbitmq': {'cpu_peak_pct': 105.62, 'mem_last': '88.92MiB'}, 'ems-load-redis': {'cpu_peak_pct': 6.53, 'mem_last': '6.355MiB'}}.

Timeline: +0 s mixed disruption; +240 s broker stop (rabbitmqctl stop_app: connections close, durable queues kept); +273 s broker start; +423 s notification worker killed (SIGKILL); +454 s notification worker starting; +466 s notification worker ready; +631 s k6 mixed-disruption finished (exit 99).

