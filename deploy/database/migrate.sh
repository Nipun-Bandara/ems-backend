#!/usr/bin/env bash
# Pre-rollout database migrations for one EMS release (docs/postgres.md#migrations).
#
#   deploy/database/migrate.sh OVERLAY_DIR [--all] [service ...] && kubectl apply -k OVERLAY_DIR
#
# For each domain service whose image changes in this release (or the services named, or all of
# them with --all), runs one Job with that release's image and migrations against that service's
# database, as its migrator role, and waits. Exits non-zero if any migration fails or times out:
# the pipeline must then stop, so the running Deployments (previous release) are never replaced.
# The application pods themselves never migrate (SPRING_FLYWAY_ENABLED=false).
#
# Requires kubectl (with kustomize), python3 and PyYAML; uses the current kubectl context.
# MIGRATE_PARALLELISM (default 3) bounds how many services migrate at once.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
[[ $# -ge 1 ]] || { sed -n '4,5p' "$0" >&2; exit 2; }
OVERLAY=$1; shift
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

kubectl kustomize "$OVERLAY" > "$WORK/release.yaml"
NS=$(python3 -c 'import sys,yaml; print([d["metadata"]["name"] for d in yaml.safe_load_all(open(sys.argv[1])) if d and d["kind"]=="Namespace"][0])' "$WORK/release.yaml")
kubectl get deployments -n "$NS" -o json > "$WORK/live.json" 2>/dev/null || echo '{"items":[]}' > "$WORK/live.json"

if ! python3 "$HERE/render_migration_jobs.py" "$WORK/release.yaml" "$WORK/live.json" "$@" > "$WORK/jobs.yaml" 2> "$WORK/jobs.txt"; then
  cat "$WORK/jobs.txt" >&2
  exit 2
fi
mapfile -t JOBS < "$WORK/jobs.txt"
if [[ ${#JOBS[@]} -eq 0 ]]; then
  echo "migrate: no service image changes in $NS; nothing to migrate"
  exit 0
fi

# Callbacks first (same content for every service), then each Job unless this release already
# ran it: a completed Job is skipped, a failed one blocks until a new release replaces it.
python3 - "$WORK/jobs.yaml" "$WORK" <<'EOF'
import sys, yaml
docs = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d]
for d in docs:
    open(f"{sys.argv[2]}/{d['kind']}-{d['metadata']['name']}.yaml", "w").write(yaml.safe_dump(d, sort_keys=False))
EOF
kubectl apply -f "$WORK/ConfigMap-ems-flyway-callbacks.yaml" >/dev/null

state() { # prints Complete, Failed or Running
  kubectl get job "$1" -n "$NS" -o jsonpath='{range .status.conditions[?(@.status=="True")]}{.type}{"\n"}{end}' 2>/dev/null \
    | grep -m1 -xE 'Complete|Failed' || echo Running
}

start_job() {
  local job=$1
  if kubectl get job "$job" -n "$NS" >/dev/null 2>&1; then
    case $(state "$job") in
      Complete) echo "migrate: $job already completed for this image; skipping" ;;
      Failed) echo "migrate: $job already FAILED for this image; fix the release and build a new image" >&2 ;;
      *) echo "migrate: $job is already running; waiting for it" ;;
    esac
  else
    kubectl create -f "$WORK/Job-$job.yaml" >/dev/null
    echo "migrate: started $job ($(kubectl get job "$job" -n "$NS" -o jsonpath='{.metadata.annotations.ems\.io/image}'))"
  fi
}

wait_jobs() { # job... ; appends failures to $failed
  local deadline=$((SECONDS + 960)) pending=("$@") next job
  while [[ ${#pending[@]} -gt 0 ]]; do
    next=()
    for job in "${pending[@]}"; do
      case $(state "$job") in
        Complete) echo "migrate: $job completed" ;;
        Failed) echo "migrate: $job FAILED" >&2; failed+=("$job") ;;
        *) next+=("$job") ;;
      esac
    done
    pending=("${next[@]+"${next[@]}"}")
    if [[ ${#pending[@]} -gt 0 ]]; then
      if (( SECONDS > deadline )); then
        echo "migrate: timed out waiting for ${pending[*]}" >&2
        failed+=("${pending[@]}")
        return
      fi
      sleep 5
    fi
  done
}

# Databases are independent, so services migrate in parallel, MIGRATE_PARALLELISM at a time.
# No further batch starts once one has failed.
PARALLELISM=${MIGRATE_PARALLELISM:-3}
failed=()
for ((i = 0; i < ${#JOBS[@]}; i += PARALLELISM)); do
  batch=("${JOBS[@]:i:PARALLELISM}")
  for job in "${batch[@]}"; do start_job "$job"; done
  wait_jobs "${batch[@]}"
  [[ ${#failed[@]} -eq 0 ]] || break
done

if [[ ${#failed[@]} -gt 0 ]]; then
  for job in "${failed[@]}"; do
    echo "---- $job (last log lines) ----" >&2
    kubectl logs "job/$job" -n "$NS" --tail=40 2>&1 | grep -E 'ERROR|Caused by|Message|Migrating|Successfully|FlywayException' >&2 || true
  done
  echo "migrate: ROLLOUT BLOCKED: ${#failed[@]} migration(s) failed; the running release is unchanged" >&2
  exit 1
fi
echo "migrate: all ${#JOBS[@]} migration(s) completed in $NS"
