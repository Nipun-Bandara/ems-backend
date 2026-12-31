#!/usr/bin/env python3
"""Readable report of one load-test session (docs/performance.md).

    report.py RESULTS_DIR      -> RESULTS_DIR/report.md (+ report.json, the same numbers)

Inputs, all in RESULTS_DIR: raw-*.csv.gz (every k6 sample), summary-*.json, exit-*, samples.jsonl,
events.jsonl, checks-*.json, environment.json. The budgets below are the ones documented in
docs/performance.md before the first run; change both together.
"""
import csv
import gzip
import json
import sys
from collections import defaultdict
from pathlib import Path

BUDGETS = {  # (description, limit, unit)
    "read_p95_ms": ("ordinary reads, p95", 500, "ms"),
    "mutation_p95_ms": ("synchronous mutations, p95", 1000, "ms"),
    "login_p95_ms": ("login, p95", 1000, "ms"),
    "unexpected_error_rate": ("unexpected errors (not 409/429 that a race or the probe expects)", 0.01, "ratio"),
    "workflow_p95_ms": ("approval workflow completion (accepted -> APPROVED), p95", 10000, "ms"),
    "notice_p95_ms": ("approval accepted -> employee's in-app notice, p95", 10000, "ms"),
    "recovery_s": ("backlog drained after the load stops", 120, "s"),
}


def pct(v, p):
    if not v:
        return None
    v = sorted(v)
    return v[min(len(v) - 1, max(0, round(p / 100 * len(v) + 0.5) - 1))]


def raw(path):
    """Per-request rows of one run (each http_req_duration sample is one request, with its tags)."""
    out = []
    with gzip.open(path, "rt", newline="") as f:
        for r in csv.DictReader(f):
            if r["metric_name"] != "http_req_duration":
                continue
            tags = dict(t.split("=", 1) for t in (r.get("extra_tags") or "").split("&") if "=" in t)
            out.append({"name": r["name"], "kind": tags.get("kind", ""), "status": r["status"],
                        "expected": r["expected_response"] == "true", "t": int(r["timestamp"]), "ms": float(r["metric_value"])})
    return out


def endpoints(rows):
    by = defaultdict(list)
    for e in rows:
        by[e["name"]].append(e)
    out = []
    for name, es in sorted(by.items(), key=lambda kv: -len(kv[1])):
        ms = [e["ms"] for e in es]
        statuses = defaultdict(int)
        for e in es:
            statuses[e["status"]] += 1
        out.append({"name": name, "kind": es[0]["kind"], "count": len(es), "p50": pct(ms, 50), "p95": pct(ms, 95),
                    "p99": pct(ms, 99), "max": max(ms), "statuses": dict(statuses),
                    "unexpected": sum(1 for e in es if not e["expected"])})
    return out


def phase_samples(samples, start, end):
    return [s for s in samples if start <= s["t"] <= end]


def resources(samples):
    """Peaks per service and for the infrastructure over the given samples."""
    out = {"services": {}, "postgres": {}, "rabbitmq": {}, "host": {}}
    names = sorted({n for s in samples for n in s.get("services", {})})
    for n in names:
        series = [(s["t"], s["services"][n]) for s in samples if n in s.get("services", {})]
        cpu = []
        for (t0, a), (t1, b) in zip(series, series[1:]):
            if a.get("cpu_s") is not None and b.get("cpu_s") is not None and t1 > t0 and b["cpu_s"] >= a["cpu_s"]:
                cpu.append(100 * (b["cpu_s"] - a["cpu_s"]) / (t1 - t0))
        def peak(k, scale=1.0):
            v = [d[k] * scale for _, d in series if isinstance(d.get(k), (int, float))]
            return round(max(v), 1) if v else None
        gc = [d for _, d in series if "jvm_gc_pause_seconds_sum" in d]
        def increase(k):  # counters restart with a killed process: sum the increases only
            v = [d.get(k, 0) for d in gc]
            return sum(max(0, b - a) for a, b in zip(v, v[1:])) if len(v) > 1 else None
        out["services"][n] = {
            "cpu_avg_pct_of_core": round(sum(cpu) / len(cpu), 1) if cpu else None, "cpu_peak_pct_of_core": round(max(cpu), 1) if cpu else None,
            "rss_peak_mib": peak("rss_kib", 1 / 1024), "heap_peak_mib": peak("heap_used_bytes", 1 / 2**20),
            "threads_peak": peak("jvm_threads_live_threads"), "tomcat_busy_peak": peak("tomcat_threads_busy_threads"),
            "hikari_active_peak": peak("hikaricp_connections_active"), "hikari_max": peak("hikaricp_connections_max"),
            "hikari_pending_peak": peak("hikaricp_connections_pending"),
            "hikari_acquire_max_ms": peak("hikaricp_connections_acquire_seconds_max", 1000),
            "outbox_pending_peak": peak("ems_outbox_pending"), "outbox_oldest_age_peak_s": peak("ems_outbox_oldest_age_seconds"),
            "workflow_active_peak": peak("ems_leave_workflow_active"), "workflow_overdue_peak": peak("ems_leave_workflow_overdue"),
            "gc_pause_s": round(increase("jvm_gc_pause_seconds_sum"), 2) if len(gc) > 1 else None,
            "listener_failures": round(increase("ems_messaging_listener_failures_total")) if len(gc) > 1 else None,
            "scrape_errors": sum(1 for _, d in series if "error" in d),
        }
    pg = [s["postgres"] for s in samples if isinstance(s.get("postgres"), dict) and "lock_waits" in s["postgres"]]
    if pg:
        out["postgres"] = {"lock_waits_peak": max(p["lock_waits"] for p in pg),
                           "longest_lock_wait_s": round(max(float(p["longest_lock_wait_s"] or 0) for p in pg), 2),
                           "connections_peak": max(sum((p.get("by_state") or {}).values()) for p in pg),
                           "active_peak": max((p.get("by_state") or {}).get("active", 0) for p in pg),
                           "deadlocks": int(pg[-1].get("deadlocks") or 0) - int(pg[0].get("deadlocks") or 0)}
    rq = [s["rabbitmq"] for s in samples if isinstance(s.get("rabbitmq"), dict) and "error" not in s["rabbitmq"]]
    if rq:
        out["rabbitmq"] = {"depth_peak": max(sum(a + b for a, b in q.values()) for q in rq),
                           "worst_queue": max(((n, a + b) for q in rq for n, (a, b) in q.items()), key=lambda x: x[1], default=("-", 0)),
                           "unreachable_samples": sum(1 for s in samples if isinstance(s.get("rabbitmq"), dict) and "error" in s["rabbitmq"])}
    hs = [s["host"] for s in samples if "load1" in s.get("host", {})]
    if hs:
        out["host"] = {"load1_peak": max(h["load1"] for h in hs), "mem_available_min_mib": min(h["mem_available_mib"] for h in hs)}
    cs = [s["containers"] for s in samples if isinstance(s.get("containers"), dict) and "error" not in s["containers"]]
    for c in ("ems-load-postgres", "ems-load-rabbitmq", "ems-load-redis"):
        v = [x[c]["cpu_percent"] for x in cs if c in x]
        if v:
            out.setdefault("containers", {})[c] = {"cpu_peak_pct": max(v), "mem_last": [x[c]["mem"] for x in cs if c in x][-1]}
    return out


def fmt(v, unit=""):
    if v is None:
        return "–"
    if isinstance(v, float):
        v = round(v, 1) if v >= 10 else round(v, 2)
    return f"{v}{unit}"


def verdict(value, limit, lower_is_better=True):
    if value is None:
        return "not measured"
    return "**pass**" if value < limit else "**FAIL**"


def main():
    d = Path(sys.argv[1])
    env = json.loads((d / "environment.json").read_text())
    events = [json.loads(l) for l in (d / "events.jsonl").read_text().splitlines()]
    if (d / "samples.jsonl").exists():
        samples = [json.loads(l) for l in (d / "samples.jsonl").read_text().splitlines()]
    elif (d / "samples.jsonl.gz").exists():  # committed sessions keep it compressed
        samples = [json.loads(l) for l in gzip.open(d / "samples.jsonl.gz", "rt").read().splitlines()]
    else:
        samples = []
    ev = lambda prefix: next((e["t"] for e in events if e["event"].startswith(prefix)), None)
    runs = {}
    for name, start, end in (("login", "login run", "k6 login finished"),
                             ("mixed-baseline", "mixed baseline", "k6 mixed-baseline finished"),
                             ("mixed-disruption", "mixed disruption", "k6 mixed-disruption finished")):
        p = d / f"raw-{name}.csv.gz"
        if not p.exists():
            continue
        rows = raw(p)
        summary = json.loads((d / f"summary-{name}.json").read_text()) if (d / f"summary-{name}.json").exists() else {}
        checks_file = d / f"checks-{name.split('-', 1)[1]}.json" if name != "login" else None
        checks = json.loads(checks_file.read_text()) if checks_file and checks_file.exists() else None
        counters = {k: summary.get("metrics", {}).get(k, {}).get("values", {}).get("count", 0)
                    for k in ("expected_409", "expected_429", "unexpected_status", "decisions", "submissions")}
        k6_checks = {c["name"]: (c["passes"], c["fails"]) for c in summary.get("root_group", {}).get("checks", [])}
        t0, t1 = ev(start), ev(end)
        def kind_p95(kind):
            return pct([e["ms"] for e in rows if e["kind"] == kind], 95)
        # Expected answers (a race's 409, the probe's 429) are not errors; everything else non-2xx is.
        # Disruption windows: from a component going down until 15 s after it is back. Requests
        # inside them are reported, not judged against the error budget (docs/performance.md).
        windows, down = [], None
        for e in events:
            if t0 and t1 and t0 <= e["t"] <= t1:
                if e["event"].startswith(("broker stop", "notification worker killed")):
                    down = e["t"]
                elif e["event"].startswith(("broker start", "notification worker ready")) and down:
                    windows.append((down, e["t"] + 15)); down = None
        inside = lambda e: any(a - 1 <= e["t"] <= b for a, b in windows)  # k6 timestamps are whole seconds
        considered = [e for e in rows if e["kind"] != "probe" and not inside(e)]
        in_windows = [e for e in rows if inside(e)]
        runs[name] = {
            "window": [t0, t1], "requests": len(rows), "rps": round(len(rows) / (t1 - t0), 1) if t0 and t1 else None,
            "exit": (d / f"exit-{name}").read_text().strip() if (d / f"exit-{name}").exists() else None,
            "read_p95_ms": kind_p95("read"), "mutation_p95_ms": kind_p95("mutation"), "login_p95_ms": kind_p95("login"),
            "unexpected_error_rate": (sum(1 for e in considered if not e["expected"]) / len(considered)) if considered else None,
            "disruption_windows": [[round(a - t0), round(b - t0)] for a, b in windows],
            "window_requests": len(in_windows),
            "window_unexpected": {f"{n} {st}": sum(1 for e in in_windows if not e["expected"] and e["name"] == n and e["status"] == st)
                                  for n, st in {(e["name"], e["status"]) for e in in_windows if not e["expected"]}},
            "status_429": sum(1 for e in rows if e["status"] == "429"), "counters": counters, "k6_checks": k6_checks,
            "endpoints": endpoints(rows), "resources": resources(phase_samples(samples, t0 or 0, t1 or 1e12)), "checks": checks,
            "client_workflow_ms": summary.get("metrics", {}).get("async_workflow_client_ms", {}).get("values"),
        }
    (d / "report.json").write_text(json.dumps({"environment": env, "runs": runs, "events": events}, indent=1))

    L = []
    w = L.append
    h = env["host"]
    w(f"# Load test report — {d.name}\n")
    w(f"Commit `{env['commit'][:12]}`{' (with uncommitted changes)' if env['dirty'] else ''}. "
      f"Host: {h['cpu']}, {h['logical_cpus']} logical CPUs, {h['mem_total_mib']} MiB "
      f"({h['mem_available_mib_at_start']} MiB available at start). One replica of each of "
      f"{', '.join(env['replicas'])}. JVM: `{env['jvm_options'].replace('JVM_OPTS=(', '').strip(' )')}`. "
      f"k6 `{env['k6_image'].split('@')[0]}`. Profile: ramp {env['profile']['ramp']}, steady {env['profile']['steady']}.\n")
    w("This is one laptop running every component. The numbers describe this setup; they are not a production capacity or SLA (docs/performance.md).\n")

    w("## Budgets\n")
    w("| Budget | Limit | Run | Measured | Result |\n|---|---|---|---|---|")
    for name, r in runs.items():
        keys = ["login_p95_ms", "unexpected_error_rate"] if name == "login" else ["read_p95_ms", "mutation_p95_ms", "unexpected_error_rate"]
        for k in keys:
            desc, limit, unit = BUDGETS[k]
            v = r[k]
            shown = f"{v * 100:.2f} %" if unit == "ratio" and v is not None else fmt(v, " " + unit)
            lim = f"{limit * 100:.0f} %" if unit == "ratio" else f"{limit} {unit}"
            w(f"| {desc} | < {lim} | {name} | {shown} | {verdict(v, limit)} |")
        c = r["checks"]
        if c:
            for k, key in (("workflow_p95_ms", "approval_workflow"), ("notice_p95_ms", "approval_to_notice")):
                desc, limit, unit = BUDGETS[k]
                v = c["latency_ms"][key]["p95"]
                w(f"| {desc} | < {limit} {unit} | {name} | {fmt(v, ' ms')} (n={c['latency_ms'][key]['count']}) | {verdict(v, limit)} |")
            desc, limit, unit = BUDGETS["recovery_s"]
            w(f"| {desc} | < {limit} s | {name} | {fmt(c['settle_seconds'], ' s')} | {verdict(c['settle_seconds'], limit)} |")
            w(f"| invariants (balances, decisions, debits, notices, stuck work) | 0 violations | {name} | "
              f"{len(c['failures'])} | {'**pass**' if not c['failures'] else '**FAIL**: ' + '; '.join(c['failures'])} |")
        if r.get("disruption_windows"):
            w(f"| errors inside the disruption windows {r['disruption_windows']} s (reported, not judged) | – | {name} | "
              f"{sum(r['window_unexpected'].values())} of {r['window_requests']}: {r['window_unexpected']} | reported |")
    w("")

    for name, r in runs.items():
        w(f"## Run `{name}`\n")
        w(f"{r['requests']} requests, {fmt(r['rps'])} per second on average; k6 exit {r['exit']} (99 = a k6 threshold failed). "
          f"Expected 409s (races): {r['counters']['expected_409']}; expected 429s (probe): {r['counters']['expected_429']}; "
          f"all 429s: {r['status_429']}; unexpected statuses: {r['counters']['unexpected_status']}. "
          f"Submissions accepted: {r['counters']['submissions']}; decisions: {r['counters']['decisions']}.\n")
        if r["k6_checks"]:
            w("Checks: " + "; ".join(f"{n} {p}/{p + f}" for n, (p, f) in r["k6_checks"].items()) + ".\n")
        w("| Endpoint | Kind | Count | p50 ms | p95 ms | p99 ms | max ms | Statuses | Unexpected |\n|---|---|---|---|---|---|---|---|---|")
        for e in r["endpoints"]:
            st = ", ".join(f"{k}×{v}" for k, v in sorted(e["statuses"].items()))
            w(f"| {e['name']} | {e['kind']} | {e['count']} | {fmt(e['p50'])} | {fmt(e['p95'])} | {fmt(e['p99'])} | {fmt(e['max'])} | {st} | {e['unexpected']} |")
        w("")
        if r["client_workflow_ms"]:
            cw = r["client_workflow_ms"]
            w(f"Client view of approvals (manager polls the workflow every 3-5 s, so this is coarse): "
              f"p50 {fmt(cw.get('med'))} ms, p95 {fmt(cw.get('p(95)'))} ms, max {fmt(cw.get('max'))} ms.\n")
        c = r["checks"]
        if c:
            lat = c["latency_ms"]
            w(f"Stored timestamps: approval workflow p50 {fmt(lat['approval_workflow']['p50'])} / p95 {fmt(lat['approval_workflow']['p95'])} / "
              f"max {fmt(lat['approval_workflow']['max'])} ms; approval to notice p50 {fmt(lat['approval_to_notice']['p50'])} / "
              f"p95 {fmt(lat['approval_to_notice']['p95'])} / max {fmt(lat['approval_to_notice']['max'])} ms. "
              f"Run: {c['run_counts']}. Request states after the run: {c['request_states']}; workflows: {c['workflow_states']}.\n")
            inv = c["invariants"]
            w("Invariants after draining: " + ", ".join(f"{k} {v}" for k, v in inv.items()) + ".\n")
        res = r["resources"]
        w("| Service | CPU avg / peak (% of a core) | RSS peak MiB | Heap peak MiB | Threads | Hikari active / max | Hikari pending | Acquire max ms | Outbox pending / oldest s | GC pause s | Listener failures |\n|---|---|---|---|---|---|---|---|---|---|---|")
        for n, s in res["services"].items():
            w(f"| {n} | {fmt(s['cpu_avg_pct_of_core'])} / {fmt(s['cpu_peak_pct_of_core'])} | {fmt(s['rss_peak_mib'])} | {fmt(s['heap_peak_mib'])} | "
              f"{fmt(s['threads_peak'])} | {fmt(s['hikari_active_peak'])} / {fmt(s['hikari_max'])} | "
              f"{fmt(s['hikari_pending_peak'])} | {fmt(s['hikari_acquire_max_ms'])} | {fmt(s['outbox_pending_peak'])} / {fmt(s['outbox_oldest_age_peak_s'])} | "
              f"{fmt(s['gc_pause_s'])} | {fmt(s['listener_failures'])} |")
        w("")
        w(f"PostgreSQL: {res['postgres']}. RabbitMQ: {res['rabbitmq']}. Host: {res['host']}. Containers: {res.get('containers', {})}.\n")
        if name == "mixed-disruption":
            w("Timeline: " + "; ".join(f"+{e['t'] - r['window'][0]:.0f} s {e['event']}" for e in events
                                       if r["window"][0] and r["window"][0] <= e["t"] <= (r["window"][1] or 1e12)) + ".\n")
    (d / "report.md").write_text("\n".join(L) + "\n")


if __name__ == "__main__":
    main()
