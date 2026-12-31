#!/usr/bin/env bash
# Recreates the whole load workload and its report (docs/performance.md):
#
#   load-tests/run.sh [--keep] [--no-disruption]
#
#   1. disposable stack and seed (load-tests/stack.sh up)
#   2. sampler (load-tests/sampler.py) for the whole session
#   3. login run: logins on their own, plus the rate-limiter probe (k6 RUN=login)
#   4. mixed run "baseline": 25 concurrent active users (k6 RUN=mixed), then checks.py
#   5. mixed run "disruption": the same load while the broker stops for 30 s and the
#      notification worker is killed for 30 s, then checks.py (recovery, invariants)
#   6. report (load-tests/report.py) and teardown (unless --keep)
#
# Results go to load-tests/results/<UTC time>/: raw k6 samples (raw-*.csv.gz), k6 summaries,
# samples.jsonl, events.jsonl, checks-*.json, environment.json and report.md.
# Tunables (environment): RAMP (2m), STEADY (8m), LOGIN_RATE (2/s), LOGIN_DURATION (2m),
# BROKER_DOWN_AT (240 s into the disruption run), WORKER_DOWN_AT (420 s), OUTAGE (30 s).
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/.." && pwd)
K6_IMAGE="grafana/k6:2.4.0@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276"
KEEP=false DISRUPTION=true
for arg in "$@"; do
  case "$arg" in
    --keep) KEEP=true ;;
    --no-disruption) DISRUPTION=false ;;
    *) sed -n '2,20p' "$0"; exit 2 ;;
  esac
done
RAMP=${RAMP:-2m} STEADY=${STEADY:-8m} LOGIN_RATE=${LOGIN_RATE:-2} LOGIN_DURATION=${LOGIN_DURATION:-2m}
BROKER_DOWN_AT=${BROKER_DOWN_AT:-240} WORKER_DOWN_AT=${WORKER_DOWN_AT:-420} OUTAGE=${OUTAGE:-30}

RESULTS="$HERE/results/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$RESULTS"
EVENTS="$RESULTS/events.jsonl"
event() { printf '{"t":%s,"event":"%s"}\n' "$(date +%s.%N | cut -c1-14)" "$1" >>"$EVENTS"; echo "[$(date +%H:%M:%S)] $1"; }

# --- preflight ---------------------------------------------------------------------------------
docker info >/dev/null 2>&1 || { echo "Docker is not running" >&2; exit 1; }
for m in identity-service org-service employee-service leave-service notification-service engagement-service api-gateway; do
  ls "$REPO/$m"/target/"$m"-*.jar >/dev/null 2>&1 || { echo "no jar for $m: run 'mvn -B -DskipTests package' first" >&2; exit 1; }
done
docker image inspect "$K6_IMAGE" >/dev/null 2>&1 || docker pull -q "$K6_IMAGE"
avail=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo)
(( avail >= 3500 )) || echo "warning: only ${avail} MiB available; the stack needs about 3.5 GiB" >&2

python3 - "$RESULTS/environment.json" <<EOF
import json, os, platform, subprocess, sys
def sh(*a):
    return subprocess.run(a, capture_output=True, text=True).stdout.strip()
cpu = next((l.split(":", 1)[1].strip() for l in open("/proc/cpuinfo") if l.startswith("model name")), "")
mem = next(int(l.split()[1]) // 1024 for l in open("/proc/meminfo") if l.startswith("MemTotal"))
json.dump({
  "commit": sh("git", "-C", "$REPO", "rev-parse", "HEAD"), "dirty": bool(sh("git", "-C", "$REPO", "status", "--porcelain")),
  "host": {"cpu": cpu, "logical_cpus": os.cpu_count(), "mem_total_mib": mem, "kernel": platform.release(),
           "mem_available_mib_at_start": $avail},
  "java": sh("java", "-version") or subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0],
  "docker": sh("docker", "version", "--format", "{{.Server.Version}}"),
  "k6_image": "$K6_IMAGE",
  "replicas": {s: 1 for s in ["identity", "org", "employee", "leave", "notification", "engagement", "gateway"]},
  "jvm_options": sh("bash", "-c", "grep -A1 '^JVM_OPTS=' $HERE/stack.sh | tr -s ' \n' ' '"),
  "profile": {"ramp": "$RAMP", "steady": "$STEADY", "login_rate_per_s": $LOGIN_RATE, "login_duration": "$LOGIN_DURATION",
              "broker_down_at_s": $BROKER_DOWN_AT, "worker_down_at_s": $WORKER_DOWN_AT, "outage_s": $OUTAGE,
              "disruption": "$DISRUPTION" == "true"},
}, open(sys.argv[1], "w"), indent=1)
EOF

SAMPLER_STOP="$RESULTS/.stop-sampler"
cleanup() {
  touch "$SAMPLER_STOP"
  [[ -n "${DISRUPT_PID:-}" ]] && kill "$DISRUPT_PID" 2>/dev/null || true
  # Never leave the broker stopped behind a failed run.
  docker exec ems-load-rabbitmq rabbitmqctl -q start_app >/dev/null 2>&1 || true
  if [[ "$KEEP" == false ]]; then "$HERE/stack.sh" down >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

k6() { # RUN LABEL
  local name=$1; [[ "$1" == mixed ]] && name="mixed-$2"
  docker run --rm --network host -u "$(id -u):$(id -g)" \
    -v "$HERE:/load:ro" -v "$RESULTS:/out" \
    -e RUN="$1" -e LABEL="$2" -e SEED=/load/.state/seed.json -e BASE_URL=http://127.0.0.1:47080 -e OUT=/out \
    -e RAMP="$RAMP" -e STEADY="$STEADY" -e LOGIN_RATE="$LOGIN_RATE" -e LOGIN_DURATION="$LOGIN_DURATION" \
    -e K6_NO_USAGE_REPORT=true \
    "$K6_IMAGE" run --quiet --out "csv=/out/raw-$name.csv.gz" /load/k6/ems.js >"$RESULTS/k6-$name.log" 2>&1 \
    && echo 0 >"$RESULTS/exit-$name" || echo $? >"$RESULTS/exit-$name"
  event "k6 $name finished (exit $(cat "$RESULTS/exit-$name"))"
}

# --- 1-2. stack, seed, sampler -----------------------------------------------------------------
event "stack up"
"$HERE/stack.sh" up 2>&1 | tee "$RESULTS/stack.log"
[[ ${PIPESTATUS[0]} -eq 0 ]] || exit 1
python3 "$HERE/sampler.py" "$RESULTS/samples.jsonl" "$SAMPLER_STOP" &
event "seeded; sampler started"

# --- 3. login ------------------------------------------------------------------------------------
event "login run"
k6 login -

# --- 4. baseline -------------------------------------------------------------------------------
since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
event "mixed baseline"
k6 mixed baseline
event "checks baseline"
python3 "$HERE/checks.py" "$RESULTS/checks-baseline.json" --since "$since" || true

# --- 5. disruption -----------------------------------------------------------------------------
if [[ "$DISRUPTION" == true ]]; then
  since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  (
    sleep "$BROKER_DOWN_AT"
    event "broker stop (rabbitmqctl stop_app: connections close, durable queues kept)"
    docker exec ems-load-rabbitmq rabbitmqctl -q stop_app
    sleep "$OUTAGE"
    docker exec ems-load-rabbitmq rabbitmqctl -q start_app
    event "broker start"
    sleep $(( WORKER_DOWN_AT - BROKER_DOWN_AT - OUTAGE ))
    event "notification worker killed (SIGKILL)"
    "$HERE/stack.sh" kill notification
    sleep "$OUTAGE"
    event "notification worker starting"
    "$HERE/stack.sh" start notification >/dev/null
    event "notification worker ready"
  ) &
  DISRUPT_PID=$!
  event "mixed disruption"
  k6 mixed disruption
  wait "$DISRUPT_PID" || true; DISRUPT_PID=
  event "checks disruption"
  python3 "$HERE/checks.py" "$RESULTS/checks-disruption.json" --since "$since" || true
fi

# --- 6. report ---------------------------------------------------------------------------------
touch "$SAMPLER_STOP"; sleep 6
event "report"
python3 "$HERE/report.py" "$RESULTS"
gzip -9 "$RESULTS/samples.jsonl"
rm -f "$SAMPLER_STOP"
echo "report: $RESULTS/report.md"
