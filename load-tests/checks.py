#!/usr/bin/env python3
"""After a run: wait for the backlog to drain (bounded), then check the invariants and measure
the asynchronous latencies from the stored timestamps (docs/performance.md).

    checks.py OUT_JSON --since ISO_INSTANT [--settle-timeout 300]

Reads only the disposable ems-load databases (guarded by ems_load_guard) and the load broker's
management API. This is test tooling: the services themselves never read each other's tables.
Exit 1 when an invariant fails or the backlog does not drain in time.
"""
import argparse
import base64
import json
import subprocess
import sys
import time
import urllib.request

PG = "ems-load-postgres"
RABBIT_API = "http://127.0.0.1:45673/api/queues"
DATABASES = ["identity_db", "org_db", "employee_db", "leave_db", "engagement_db", "notification_db"]
TERMINAL = ("APPROVED", "APPROVAL_FAILED", "CANCELLED")


def psql(db, sql):
    r = subprocess.run(["docker", "exec", PG, "psql", "-U", "ems", "-d", db, "-tAF", "\t", "-c", sql],
                       capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"{db}: {r.stderr.strip()}")
    return [line.split("\t") for line in r.stdout.splitlines() if line]


def one(db, sql):
    rows = psql(db, sql)
    return rows[0][0] if rows else None


def queues():
    req = urllib.request.Request(RABBIT_API, headers={"Authorization": "Basic " + base64.b64encode(b"ems:ems_load").decode()})
    with urllib.request.urlopen(req, timeout=10) as r:
        return {q["name"]: q.get("messages", 0) for q in json.load(r)}


def backlog():
    outbox = {}
    for db in DATABASES:
        if one(db, "SELECT to_regclass('public.outbox_event') IS NOT NULL") == "t":
            outbox[db] = int(one(db, "SELECT count(*) FROM outbox_event WHERE sent_at IS NULL"))
    q = queues()
    unfinished = int(one("leave_db", f"SELECT count(*) FROM leave_workflow WHERE state NOT IN {TERMINAL}"))
    # Parked messages are a final state, not backlog: reported below.
    live = {k: v for k, v in q.items() if not any(s in k for s in ("parked", ".dlq", "dead"))}
    return outbox, live, unfinished


def pct(values, p):
    if not values:
        return None
    v = sorted(values)
    return v[min(len(v) - 1, max(0, round(p / 100 * len(v) + 0.5) - 1))]


def stats(values):
    return {"count": len(values), "p50": pct(values, 50), "p95": pct(values, 95), "p99": pct(values, 99),
            "max": max(values) if values else None}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--since", required=True, help="start of the run (UTC ISO); latencies cover workflows created after it")
    ap.add_argument("--settle-timeout", type=int, default=300)
    a = ap.parse_args()
    if one("postgres", "SELECT 1 FROM pg_database WHERE datname='ems_load_guard'") != "1":
        sys.exit("checks: refusing: not the load-test database server")

    result = {"since": a.since, "invariants": {}, "failures": []}

    # 1. Recovery: how long until nothing is waiting anywhere.
    t0, quiet, last = time.time(), 0, None
    while time.time() - t0 < a.settle_timeout:
        last = backlog()
        quiet = quiet + 1 if sum(last[0].values()) == 0 and sum(last[1].values()) == 0 and last[2] == 0 else 0
        if quiet >= 3:
            break
        time.sleep(1)
    result["settle_seconds"] = round(time.time() - t0, 1) if quiet >= 3 else None
    result["backlog_at_end"] = {"outbox_unsent": last[0], "queues": {k: v for k, v in last[1].items() if v}, "unfinished_workflows": last[2]}
    if quiet < 3:
        result["failures"].append(f"backlog did not drain within {a.settle_timeout} s: {result['backlog_at_end']}")

    inv = result["invariants"]
    # 2. No negative balance: entitlement + ledger (adjustments, debits, restores) - active reservations.
    negative = psql("leave_db", """
        SELECT e.id, e.days + coalesce((SELECT sum(b.days) FROM leave_balance_entry b WHERE b.entitlement_id = e.id), 0)
               - coalesce((SELECT sum(r.days) FROM leave_reservation r WHERE r.entitlement_id = e.id AND r.status = 'ACTIVE'), 0)
        FROM leave_entitlement e""")
    inv["entitlements"] = len(negative)
    inv["negative_balances"] = sum(1 for _, avail in negative if float(avail) < 0)
    inv["min_available_days"] = min((float(v) for _, v in negative), default=None)

    # 3. Reservation state follows the request state.
    inv["reservation_mismatches"] = int(one("leave_db", """
        SELECT count(*) FROM leave_request q JOIN leave_reservation r ON r.id = q.id
        WHERE NOT ((q.status IN ('PENDING','APPROVAL_IN_PROGRESS') AND r.status = 'ACTIVE')
                OR (q.status = 'APPROVED' AND r.status = 'TAKEN')
                OR (q.status IN ('REJECTED','CANCELLED','APPROVAL_FAILED') AND r.status = 'RELEASED'))"""))

    # 4. One debit per approved request, one restore at most, none for a request never approved.
    inv["approved_without_one_debit"] = int(one("leave_db", """
        SELECT count(*) FROM leave_request q WHERE q.status = 'APPROVED' AND (SELECT count(*) FROM leave_balance_entry b
          WHERE b.idempotency_key = 'reservation:' || q.id AND b.kind = 'TAKEN') <> 1"""))
    inv["debit_without_approval_net"] = int(one("leave_db", """
        SELECT count(*) FROM leave_request q WHERE q.status IN ('REJECTED','CANCELLED','APPROVAL_FAILED')
          AND coalesce((SELECT sum(b.days) FROM leave_balance_entry b WHERE b.idempotency_key IN
              ('reservation:' || q.id, 'reservation:restore:' || q.id)), 0) <> 0"""))

    # 5. Duplicate decisions: at most one approval start or rejection per request, never both.
    inv["duplicate_decisions"] = int(one("leave_db", """
        SELECT count(*) FROM (SELECT request_id FROM leave_request_action WHERE action IN ('APPROVE','REJECTED')
          GROUP BY request_id HAVING count(*) > 1) d"""))
    inv["approve_workflows_per_request_gt1"] = int(one("leave_db", """
        SELECT count(*) FROM (SELECT request_id FROM leave_workflow WHERE operation = 'APPROVE'
          GROUP BY request_id HAVING count(*) > 1) d"""))

    # 6. Nothing stuck once drained.
    inv["requests_in_progress"] = int(one("leave_db", "SELECT count(*) FROM leave_request WHERE status = 'APPROVAL_IN_PROGRESS'"))
    inv["unfinished_workflows"] = last[2]
    inv["outbox_exhausted"] = {db: int(one(db, "SELECT count(*) FROM outbox_event WHERE sent_at IS NULL AND attempts >= 10"))
                               for db in last[0]} if last else {}
    q = queues()
    inv["parked_messages"] = {k: v for k, v in q.items() if v and any(s in k for s in ("parked", ".dlq", "dead"))}

    # 7. Delivery: each approved request gave its owner exactly one LEAVE_APPROVED notice.
    approved = {r[0] for r in psql("leave_db", "SELECT id FROM leave_request WHERE status = 'APPROVED'")}
    notified = {}
    for key, n in psql("notification_db", "SELECT dedupe_key, count(*) FROM user_notification WHERE kind = 'LEAVE_APPROVED' GROUP BY dedupe_key"):
        notified[key.split(":", 1)[1]] = int(n)
    inv["approved_requests"] = len(approved)
    inv["approved_without_notice"] = len(approved - set(notified))
    inv["duplicate_notices"] = sum(1 for n in notified.values() if n > 1)
    states = dict(psql("leave_db", "SELECT status, count(*) FROM leave_request GROUP BY status"))
    result["request_states"] = {k: int(v) for k, v in states.items()}
    result["workflow_states"] = {k: int(v) for k, v in psql("leave_db", "SELECT state, count(*) FROM leave_workflow GROUP BY state")}

    # 8. Async latencies of this run, from stored timestamps (milliseconds).
    wf = psql("leave_db", f"""
        SELECT w.request_id, w.state, extract(epoch FROM w.created_at) * 1000, extract(epoch FROM w.updated_at) * 1000
        FROM leave_workflow w WHERE w.operation = 'APPROVE' AND w.created_at >= '{a.since}'""")
    done = [(rid, float(c), float(u)) for rid, s, c, u in wf if s == "APPROVED"]
    notes = dict(psql("notification_db", f"""
        SELECT split_part(dedupe_key, ':', 2), extract(epoch FROM created_at) * 1000 FROM user_notification
        WHERE kind = 'LEAVE_APPROVED' AND created_at >= '{a.since}'"""))
    result["latency_ms"] = {
        "approval_workflow": stats([u - c for _, c, u in done]),
        "approval_to_notice": stats([float(notes[r]) - c for r, c, _ in done if r in notes]),
    }
    result["run_counts"] = {"approvals_started": len(wf), "approved": len(done),
                            "failed": sum(1 for _, s, _, _ in wf if s == "APPROVAL_FAILED")}

    for k in ("negative_balances", "reservation_mismatches", "approved_without_one_debit", "debit_without_approval_net",
              "duplicate_decisions", "approve_workflows_per_request_gt1", "requests_in_progress", "unfinished_workflows",
              "approved_without_notice", "duplicate_notices"):
        if inv[k]:
            result["failures"].append(f"{k}: {inv[k]}")
    if any(inv["outbox_exhausted"].values()):
        result["failures"].append(f"outbox_exhausted: {inv['outbox_exhausted']}")
    with open(a.out, "w") as f:
        json.dump(result, f, indent=1)
    print(f"checks: settled in {result['settle_seconds']} s; failures: {result['failures'] or 'none'}")
    sys.exit(1 if result["failures"] else 0)


if __name__ == "__main__":
    main()
