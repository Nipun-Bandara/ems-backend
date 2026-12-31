#!/usr/bin/env python3
"""Resource and backlog samples during a run, one JSON line every INTERVAL seconds, until the
STOP file appears (docs/performance.md, "What is observed").

    sampler.py OUT_JSONL STOP_FILE [--interval 5]

Per service (from its private management port, /actuator/prometheus, and /proc): process CPU,
resident memory, heap, live threads, Hikari active/pending/max and acquire time, Tomcat busy
threads, outbox pending/oldest age/exhausted, listener failures, parked messages, leave workflow
active/overdue. Infrastructure: container CPU/memory (docker stats), PostgreSQL connections by
state, ungranted locks and the longest lock wait, RabbitMQ ready/unacked per queue, host load
and available memory.
"""
import argparse
import base64
import json
import os
import re
import subprocess
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVICES = {"identity": 47181, "org": 47184, "notification": 47191, "employee": 47183,
            "leave": 47185, "engagement": 47189, "gateway": 47180}
METRICS = ("process_cpu_usage", "jvm_memory_used_bytes", "jvm_threads_live_threads", "hikaricp_connections_active",
           "hikaricp_connections_pending", "hikaricp_connections_max", "hikaricp_connections_acquire_seconds_max",
           "tomcat_threads_busy_threads", "ems_outbox_pending", "ems_outbox_oldest_age_seconds", "ems_outbox_exhausted",
           "ems_messaging_listener_failures_total", "ems_messaging_parked_total", "ems_leave_workflow_active",
           "ems_leave_workflow_overdue", "jvm_gc_pause_seconds_sum", "jvm_gc_pause_seconds_count")
LINE = re.compile(r"^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)")
CONTAINERS = ["ems-load-postgres", "ems-load-rabbitmq", "ems-load-redis"]


def scrape(port):
    with urllib.request.urlopen(f"http://127.0.0.1:{port}/actuator/prometheus", timeout=4) as r:
        text = r.read().decode()
    out = {}
    for line in text.splitlines():
        m = LINE.match(line)
        if not m or m.group(1) not in METRICS:
            continue
        name, labels, value = m.group(1), m.group(2) or "", float(m.group(3))
        if name == "jvm_memory_used_bytes":
            if 'area="heap"' not in labels:
                continue
            name = "heap_used_bytes"
        out[name] = out.get(name, 0.0) + value  # summed over pools, queues, ids
    return out


def proc(name):
    """Resident memory (KiB) and CPU seconds used so far, from /proc: the report turns CPU
    seconds into the share of one core between samples."""
    try:
        pid = (HERE / ".state/pids" / name).read_text().strip()
        rss = next(int(l.split()[1]) for l in Path(f"/proc/{pid}/status").read_text().splitlines() if l.startswith("VmRSS:"))
        fields = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return {"rss_kib": rss, "cpu_s": (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK")}
    except (OSError, ValueError, StopIteration):
        return {"rss_kib": None, "cpu_s": None}


def docker_stats():
    r = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{json .}}", *CONTAINERS],
                       capture_output=True, text=True, timeout=20)
    out = {}
    for line in r.stdout.splitlines():
        d = json.loads(line)
        out[d["Name"]] = {"cpu_percent": float(d["CPUPerc"].rstrip("%") or 0), "mem": d["MemUsage"].split(" / ")[0]}
    return out


def postgres():
    sql = """SELECT json_build_object(
      'by_state', (SELECT json_object_agg(coalesce(state, 'background'), n) FROM
                    (SELECT state, count(*) n FROM pg_stat_activity WHERE datname IS NOT NULL GROUP BY state) s),
      'lock_waits', (SELECT count(*) FROM pg_locks WHERE NOT granted),
      'longest_lock_wait_s', (SELECT coalesce(max(extract(epoch FROM now() - query_start)), 0) FROM pg_stat_activity
                              WHERE wait_event_type = 'Lock'),
      'deadlocks', (SELECT sum(deadlocks) FROM pg_stat_database))"""
    r = subprocess.run(["docker", "exec", "ems-load-postgres", "psql", "-U", "ems", "-d", "postgres", "-tAc", sql],
                       capture_output=True, text=True, timeout=10)
    return json.loads(r.stdout) if r.returncode == 0 else {"error": r.stderr.strip()[:200]}


def rabbit():
    req = urllib.request.Request("http://127.0.0.1:45673/api/queues",
                                 headers={"Authorization": "Basic " + base64.b64encode(b"ems:ems_load").decode()})
    with urllib.request.urlopen(req, timeout=5) as r:
        return {q["name"]: [q.get("messages_ready", 0), q.get("messages_unacknowledged", 0)] for q in json.load(r)}


def host():
    mem = dict(line.split(":", 1) for line in Path("/proc/meminfo").read_text().splitlines())
    return {"load1": float(Path("/proc/loadavg").read_text().split()[0]),
            "mem_available_mib": int(mem["MemAvailable"].split()[0]) // 1024}


def safe(fn, *a):
    try:
        return fn(*a)
    except Exception as e:  # a down component is a finding, not a sampler crash
        return {"error": type(e).__name__ + ": " + str(e)[:120]}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("stop")
    ap.add_argument("--interval", type=float, default=5)
    a = ap.parse_args()
    with open(a.out, "a") as f:
        while not os.path.exists(a.stop):
            t = time.time()
            sample = {"t": round(t, 1),
                      "services": {n: {**safe(scrape, p), **proc(n)} for n, p in SERVICES.items()},
                      "postgres": safe(postgres), "rabbitmq": safe(rabbit), "host": safe(host)}
            if int(t) % 15 < a.interval:  # docker stats takes ~2 s; every third sample is enough
                sample["containers"] = safe(docker_stats)
            f.write(json.dumps(sample) + "\n")
            f.flush()
            time.sleep(max(0.5, a.interval - (time.time() - t)))


if __name__ == "__main__":
    main()
