#!/usr/bin/env bash
# Deploy one release manifest to an EMS environment (docs/cd.md, docs/release-runbook.md).
#
#     deploy/release/deploy.sh MANIFEST        deploy that release
#     deploy/release/deploy.sh --plan MANIFEST what deploying it would do; changes nothing
#     deploy/release/deploy.sh --rollback [RELEASE]
#                                              redeploy the previous healthy release, or RELEASE
#                                              from the kept history (no migrations)
#     deploy/release/deploy.sh --confirm FILE  record the release a HOLD_RECORD deploy left pending
#                                              (FILE: the promotion record to keep with it)
#     deploy/release/deploy.sh --abort         restore the recorded release over a pending one
#
# Stages, each of which stops the deploy with a clear message and leaves the running release in
# place: manifest check -> environment lock -> render pinned to the manifest's digests ->
# sealed secrets -> dependency preflight -> migration Jobs (deploy/database/migrate.sh) ->
# ordered rollout (wave 1 domain services and the frontend's asset service, wave 2 api-gateway,
# wave 3 ems-frontend; a later wave keeps its live image until the earlier ones are Ready) -> smoke test (smoke.py) ->
# record. A failure during rollout or smoke re-applies the release that was live before, but
# only when that release can run on the schema this deploy's migrations left (no newer contract
# migration): otherwise the deploy HALTS, leaves what Kubernetes kept serving, records the
# failure and the schema, and the recovery is a forward fix. Every deploy, a rollback included,
# first checks that the release can run on the environment's schema (release.py compat).
# ems-release keeps current.json, previous.json, schema.json, history.json (the last 10
# recorded manifests, for --rollback RELEASE) and last-failure.json.
#
# kubectl's current context is the target. The namespace is the render's; it, and every other
# guardrail (ResourceQuota, LimitRange), is applied by an administrator (deploy/release/rbac),
# never by this script.
#
# Environment:
#   ENVIRONMENT      development (default), staging or production: the defaults below follow it
#   APPROVAL_FILE    production only: the run's approvals (GitHub API JSON); a deploy or
#                    rollback without an approval for environment "production" is refused
#   OVERLAY          overlay to pin (default deploy/k8s/overlays/$ENVIRONMENT)
#   SECRETS_DIR      sealed secrets applied first (default deploy/secrets/$ENVIRONMENT)
#   PREFLIGHT        dependency preflight command (default: deploy/secrets/preflight.py
#                    $ENVIRONMENT --context <current context>)
#   HOLD_RECORD      true: after the smoke test, leave the release pending (ems-release
#                    pending.json) and keep the deploy lock, for checks that run elsewhere (the
#                    staging browser suite); --confirm records it, --abort restores the live one
#   SMOKE_OPS        true: the smoke test adds the operational checks (smoke.py --ops)
#   SMOKE_BASE_URL   default https://<PUBLIC_HOST of the render>; SMOKE_RESOLVE, SMOKE_CACERT
#                    pass through to smoke.py, as do EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD
#   SMOKE_BOOTSTRAP  true: allowed only for the first release in an empty environment, which
#                    has no smoke account yet; runs the anonymous smoke checks only
#   ROLLOUT_TIMEOUT  per Deployment (default 600s); SMOKE_TIMEOUT for the whole smoke test (300s)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
ENVIRONMENT="${ENVIRONMENT:-development}"
case "$ENVIRONMENT" in development|staging|production) ;; *) echo "deploy: ENVIRONMENT must be development, staging or production" >&2; exit 2 ;; esac
OVERLAY="${OVERLAY:-$REPO/deploy/k8s/overlays/$ENVIRONMENT}"
SECRETS_DIR="${SECRETS_DIR:-$REPO/deploy/secrets/$ENVIRONMENT}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
RELEASE_PY="$HERE/release.py"
WORK=$(mktemp -d)
STAGE=start
ROLLBACK_MODE=false
APPLIED=false
KEEP_LOCK=false
MIGRATED=false
PLAN_MODE=false
FINISH=""
ROLLBACK_TO=""

case "${1:-}" in
  --rollback) ROLLBACK_MODE=true; ROLLBACK_TO="${2:-}" ;;
  --plan) PLAN_MODE=true; MANIFEST=$(realpath "${2:?--plan needs a manifest}") ;;
  --confirm) FINISH=confirm; RECORD_FILE=$(realpath "${2:?--confirm needs the promotion record file}") ;;
  --abort) FINISH=abort ;;
  ""|-h|--help) sed -n '2,13p' "$0" >&2; exit 2 ;;
  *) MANIFEST=$(realpath "$1") ;;
esac

summary() { [[ -n "${GITHUB_STEP_SUMMARY:-}" ]] && echo "$*" >>"$GITHUB_STEP_SUMMARY"; return 0; }
stage() { STAGE=$1; echo; echo "== $*"; }
die() {
  echo "DEPLOY FAILED at stage '$STAGE': $*" >&2
  summary "### Deploy failed at \`$STAGE\`"$'\n\n'"$*"
  exit 1
}

# --- release record (ConfigMap ems-release: the current and the previous healthy release) ------
record_get() { kubectl -n "$NS" get configmap ems-release -o "jsonpath={.data.${1//./\\.}}" 2>/dev/null || true; }
record_write() { # KEY=FILE ... (KEY=- deletes KEY); every other key is kept
  local k args=()
  for k in current previous schema promotion history pending last-failure; do
    [[ " $* " == *" $k.json="* ]] && continue
    record_get "$k.json" >"$WORK/keep-$k.json"; [[ -s "$WORK/keep-$k.json" ]] && args+=(--from-file="$k.json=$WORK/keep-$k.json")
  done
  for k in "$@"; do [[ "${k#*=}" == - ]] || args+=(--from-file="$k"); done
  kubectl -n "$NS" create configmap ems-release "${args[@]}" --dry-run=client -o yaml \
    | kubectl label --local -f - app.kubernetes.io/part-of=ems -o yaml | kubectl apply -f - >/dev/null
}
history_add() { # MANIFEST: newest first, one entry per release, the last 10
  record_get history.json >"$WORK/history-old.json"
  python3 - "$WORK/history-old.json" "$1" >"$WORK/history.json" <<'EOF'
import datetime, json, sys
old = json.loads(open(sys.argv[1]).read() or "[]")
m = json.load(open(sys.argv[2]))
entry = {"release": m["release"], "recorded": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "manifest": m}
print(json.dumps([entry] + [e for e in old if e["release"] != m["release"]][:9]))
EOF
}

diagnose() { # the pods of a Deployment that are not Ready: status, recent events, logs
  local d=$1 sel p
  sel=$(kubectl -n "$NS" get deployment "$d" -o json | python3 -c 'import json,sys; print(",".join(f"{k}={v}" for k,v in json.load(sys.stdin)["spec"]["selector"]["matchLabels"].items()))')
  echo "--- $d: pods that are not Ready" >&2
  for p in $(kubectl -n "$NS" get pods -l "$sel" -o json | python3 -c '
import json, sys
for p in json.load(sys.stdin)["items"]:
    if not all(c.get("ready") for c in p.get("status", {}).get("containerStatuses", [{}])):
        print(p["metadata"]["name"])'); do
    kubectl -n "$NS" get pod "$p" -o wide --no-headers >&2 || true
    kubectl -n "$NS" get events --field-selector "involvedObject.name=$p" --sort-by=.lastTimestamp 2>/dev/null | tail -5 >&2 || true
    { kubectl -n "$NS" logs "$p" --tail=30 2>/dev/null; kubectl -n "$NS" logs "$p" --previous --tail=30 2>/dev/null; } | tail -40 >&2 || true
  done
}

rollout() { # wave
  local d
  for d in $(python3 "$RELEASE_PY" wave "$MANIFEST" "$1"); do
    if ! kubectl -n "$NS" rollout status "deployment/$d" --timeout="$ROLLOUT_TIMEOUT"; then
      diagnose "$d"
      return 1
    fi
  done
}

namespaced() { # what the deployer applies: everything but the administrator's guardrails
  python3 "$RELEASE_PY" objects --deploy -
}

undo_revisions() { # put back the exact pod templates live before this run (Kubernetes' own history)
  # Exact: probes, resources and env as they were, not the live digests rendered with this
  # checkout's (possibly faulty) configuration. Only Deployments this run gave a new revision,
  # except the frontend's asset service: its new pods hold the live build's static files as well
  # as this run's, which pages served during the failed rollout still ask for.
  local d rev ok=true undone=()
  while read -r d rev; do
    [[ -n "$d" ]] || continue
    echo "undo $d to revision $rev" >&2
    kubectl -n "$NS" rollout undo "deployment/$d" --to-revision="$rev" >/dev/null || ok=false
    undone+=("$d")
  done < <(kubectl -n "$NS" get deployments -o json | python3 -c '
import json, sys
R = "deployment.kubernetes.io/revision"
before = {d["metadata"]["name"]: d["metadata"].get("annotations", {}).get(R) for d in json.load(open(sys.argv[1]))["items"]}
for d in json.load(sys.stdin)["items"]:
    n = d["metadata"]["name"]; now = d["metadata"].get("annotations", {}).get(R)
    if before.get(n) and now != before[n] and n != "ems-frontend-assets":
        print(n, before[n])' "$WORK/live.json")
  for d in "${undone[@]}"; do
    kubectl -n "$NS" rollout status "deployment/$d" --timeout="$ROLLOUT_TIMEOUT" || { diagnose "$d"; ok=false; }
  done
  [[ "$ok" == true ]]
}

live_matches() { # MANIFEST: every Deployment it names runs its digest
  kubectl -n "$NS" get deployments -o json | python3 -c '
import json, sys
m = json.load(open(sys.argv[1]))["images"]
live = {d["metadata"]["name"]: d["spec"]["template"]["spec"]["containers"][0]["image"] for d in json.load(sys.stdin)["items"]}
bad = [n for n in live if n in m and live[n] != m[n]["image"]]
print("not on the restored digests: " + ", ".join(bad), file=sys.stderr) if bad else None
sys.exit(1 if bad else 0)' "$1"
}

restore_live() { # re-apply the release that was live when this deploy started; 0 only if Ready
  if [[ -z "${CURRENT:-}" || "$ROLLBACK_MODE" == true ]]; then
    echo "no earlier healthy release to restore: what was applied stays for inspection" >&2
    return 1
  fi
  echo; echo "== restoring $LIVE_RELEASE"
  echo "$CURRENT" >"$WORK/live-release.json"
  if [[ -f "$WORK/live.json" ]]; then
    if undo_revisions && live_matches "$WORK/live-release.json"; then
      echo "restored $LIVE_RELEASE: every changed Deployment is back on its previous revision and Ready" >&2
      summary "Restored \`$LIVE_RELEASE\` (previous Deployment revisions)."
      return 0
    fi
    echo "the previous revisions did not restore $LIVE_RELEASE: re-applying it from this checkout" >&2
  fi
  # No snapshot from this run (deploy.sh --abort of an earlier run), or the revisions did not
  # restore it: re-render the live release with this checkout's configuration.
  # The asset service keeps the failed release's static files too: tabs opened on it still load.
  python3 "$RELEASE_PY" render "$WORK/live-release.json" "$WORK/live-release" --overlay "$OVERLAY" --previous "$MANIFEST" >/dev/null
  kubectl kustomize "$WORK/live-release" | namespaced | kubectl apply -f - >/dev/null
  local w ok=true
  for w in 1 2 3; do MANIFEST="$WORK/live-release.json" rollout "$w" || ok=false; done
  if [[ "$ok" == true ]]; then
    echo "restored $LIVE_RELEASE: every Deployment is Ready again" >&2
    summary "Restored \`$LIVE_RELEASE\`."
  else
    echo "restoring $LIVE_RELEASE did not become Ready either: investigate now" >&2
    return 1
  fi
}

fail_record() { # OUTCOME: what a failed deploy leaves in the record (schema always, if migrated)
  local args=()
  python3 - "$RELEASE" "$STAGE" "$1" "${RELEASE_RUN_URL:-$(whoami)@$(hostname)}" >"$WORK/last-failure.json" <<'EOF'
import datetime, json, sys
print(json.dumps({"release": sys.argv[1], "stage": sys.argv[2], "outcome": sys.argv[3], "run": sys.argv[4],
                  "at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}))
EOF
  args+=(last-failure.json="$WORK/last-failure.json")
  if [[ "$MIGRATED" == true ]]; then
    python3 "$RELEASE_PY" highwater "$WORK/schema.json" "$MANIFEST" >"$WORK/schema-after.json" && args+=(schema.json="$WORK/schema-after.json")
  fi
  record_write "${args[@]}" || echo "could not write the failure to $NS/ems-release" >&2
}

on_exit() {
  local rc=$?
  if [[ $rc -ne 0 && -n "${RELEASE:-}" && -n "${NS:-}" && "${LOCKED:-false}" == true ]]; then
    if [[ "$APPLIED" != true ]]; then
      fail_record "stopped before any Deployment changed"
    elif [[ "$ROLLBACK_MODE" == true || -z "${CURRENT:-}" ]]; then
      fail_record "halted: nothing to restore"
      echo "HALTED: no earlier release to restore; what Kubernetes kept serving stays (docs/release-runbook.md, partial rollouts)" >&2
    else
      # Automatic rollback only when the live release can run on the schema left behind.
      echo "$CURRENT" >"$WORK/live-release.json"
      [[ "$MIGRATED" == true ]] && python3 "$RELEASE_PY" highwater "$WORK/schema.json" "$MANIFEST" >"$WORK/schema-after.json" \
        || cp "$WORK/schema.json" "$WORK/schema-after.json"
      if python3 "$RELEASE_PY" compat "$WORK/live-release.json" --schema "$WORK/schema-after.json" >"$WORK/restore-compat.txt" 2>&1; then
        if restore_live; then
          fail_record "restored $LIVE_RELEASE"
        else
          fail_record "halted: restoring $LIVE_RELEASE did not become Ready"
          echo "HALTED: $RELEASE failed at '$STAGE' and restoring $LIVE_RELEASE did not become Ready: investigate now" >&2
          summary "**HALTED**: \`$RELEASE\` failed at \`$STAGE\`; restoring \`$LIVE_RELEASE\` did not become Ready."
        fi
      else
        cat "$WORK/restore-compat.txt" >&2
        fail_record "halted: $LIVE_RELEASE is incompatible with the migrated schema"
        echo "HALTED: $RELEASE failed at '$STAGE' after migrations $LIVE_RELEASE cannot run on; nothing was" \
             "restored automatically. Deployments whose rollout did not finish keep their old Ready pods" \
             "(maxUnavailable 0); fix forward (docs/release-runbook.md)." >&2
        summary "**HALTED**: \`$RELEASE\` failed at \`$STAGE\`; \`$LIVE_RELEASE\` is incompatible with the migrated schema, so it was not restored. Fix forward."
      fi
    fi
  fi
  [[ -n "${NS:-}" && "${LOCKED:-false}" == true && "$KEEP_LOCK" != true ]] && kubectl -n "$NS" delete configmap ems-deploy-lock --ignore-not-found >/dev/null 2>&1
  rm -rf "$WORK"
  exit $rc
}
trap on_exit EXIT

overlay_ns() { kubectl kustomize "$OVERLAY" | python3 -c 'import sys,yaml; print([d["metadata"]["name"] for d in yaml.safe_load_all(sys.stdin) if d and d["kind"]=="Namespace"][0])'; }
release_of() { python3 -c 'import json,sys; print(json.loads(sys.argv[1])["release"] if sys.argv[1] else "none")' "$1"; }

# --- Finishing a HOLD_RECORD deploy: --confirm / --abort ---------------------------------------
if [[ -n "$FINISH" ]]; then
  stage "$FINISH"
  NS=$(overlay_ns)
  PENDING=$(record_get pending.json)
  [[ -n "$PENDING" ]] || die "no pending release in $NS/ems-release: nothing to $FINISH"
  PENDING_RELEASE=$(release_of "$PENDING")
  holder=$(kubectl -n "$NS" get configmap ems-deploy-lock -o jsonpath='{.data.release}|{.data.holder}' 2>/dev/null || true)
  [[ "$holder" == "$PENDING_RELEASE|${RELEASE_RUN_URL:-$(whoami)@$(hostname)}" ]] \
    || die "the deploy lock is not this run's hold on $PENDING_RELEASE (lock: ${holder:-none}); refusing to $FINISH"
  LOCKED=true
  CURRENT=$(record_get current.json); LIVE_RELEASE=$(release_of "$CURRENT")
  echo "$PENDING" >"$WORK/pending.json"
  if [[ "$FINISH" == confirm ]]; then
    args=(current.json="$WORK/pending.json" promotion.json="$RECORD_FILE" pending.json=-)
    if [[ -n "$CURRENT" && "$LIVE_RELEASE" != "$PENDING_RELEASE" ]]; then
      echo "$CURRENT" >"$WORK/previous.json"; args+=(previous.json="$WORK/previous.json")
    fi
    record_get schema.json >"$WORK/schema.json"
    python3 "$RELEASE_PY" highwater "$WORK/schema.json" "$WORK/pending.json" >"$WORK/schema-new.json"
    history_add "$WORK/pending.json"
    args+=(schema.json="$WORK/schema-new.json" history.json="$WORK/history.json")
  else
    MANIFEST="$WORK/pending.json"; APPLIED=true
    if [[ -n "$CURRENT" ]]; then restore_live || die "restoring $LIVE_RELEASE did not become Ready; $PENDING_RELEASE stays pending"
    else echo "no earlier release recorded: $PENDING_RELEASE stays applied for inspection" >&2; fi
    APPLIED=false
    args=(pending.json=-)
  fi
  record_write "${args[@]}"
  if [[ "$FINISH" == confirm ]]; then
    echo "recorded $PENDING_RELEASE as $NS's release (previous healthy release: $LIVE_RELEASE)"
    summary "Recorded \`$PENDING_RELEASE\` in \`$NS\`; previous \`$LIVE_RELEASE\`."
  else
    echo "aborted $PENDING_RELEASE: $NS runs and records $LIVE_RELEASE"
    summary "Aborted \`$PENDING_RELEASE\`; \`$NS\` runs \`$LIVE_RELEASE\`."
  fi
  exit 0
fi

# --- 1. Manifest --------------------------------------------------------------------------
stage "manifest"
if [[ "$ROLLBACK_MODE" == true ]]; then
  NS=$(overlay_ns)
  if [[ -n "$ROLLBACK_TO" ]]; then
    record_get history.json | python3 -c '
import json, sys
h = json.loads(sys.stdin.read() or "[]")
hit = [e for e in h if e["release"] == sys.argv[1]]
if not hit:
    sys.exit("not in the kept history; recorded: " + (", ".join(e["release"] for e in h) or "none"))
print(json.dumps(hit[0]["manifest"]))' "$ROLLBACK_TO" >"$WORK/manifest.json" || die "release $ROLLBACK_TO cannot be rolled back to in $NS"
  else
    record_get previous.json >"$WORK/manifest.json"
    [[ -s "$WORK/manifest.json" ]] || die "no previous release is recorded in $NS/ems-release"
  fi
  MANIFEST="$WORK/manifest.json"
fi
python3 "$RELEASE_PY" validate "$MANIFEST" || die "the release manifest is invalid (see above)"
RELEASE=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["release"])' "$MANIFEST")
if [[ "$ENVIRONMENT" == production && "$PLAN_MODE" == false ]]; then
  python3 "$RELEASE_PY" approved "${APPROVAL_FILE:-/nonexistent}" --environment production 2>&1 \
    || die "production changes only with a recorded approval (APPROVAL_FILE: the approvals of the run deploying it; docs/release-runbook.md)"
fi

# --- 2. Render ----------------------------------------------------------------------------
stage "render"
python3 "$RELEASE_PY" render "$MANIFEST" "$WORK/release" --overlay "$OVERLAY" >/dev/null
kubectl kustomize "$WORK/release" >"$WORK/release.yaml" || die "the overlay does not render"
NS=$(python3 -c 'import sys,yaml; print([d["metadata"]["name"] for d in yaml.safe_load_all(open(sys.argv[1])) if d and d["kind"]=="Namespace"][0])' "$WORK/release.yaml")
"$REPO/deploy/k8s/overlays/validate.py" --deployable "$WORK/release" || die "the pinned render is not deployable (see above)"
PUBLIC_HOST=$(python3 -c '
import sys, yaml
for d in yaml.safe_load_all(open(sys.argv[1])):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"].startswith("ems-endpoints"):
        print(d["data"]["PUBLIC_HOST"]); break' "$WORK/release.yaml")
echo "release $RELEASE -> namespace $NS (https://$PUBLIC_HOST), context $(kubectl config current-context)"

# --- 3. Lock: one deploy per environment at a time ---------------------------------------------
if [[ "$PLAN_MODE" == true ]]; then
  stage "plan (read-only: no lock, nothing applied)"
  CURRENT=$(record_get current.json); LIVE_RELEASE=$(release_of "$CURRENT")
  [[ -n "$CURRENT" ]] && echo "$CURRENT" >"$WORK/current.json"
  record_get schema.json >"$WORK/schema.json"
  [[ ! -s "$WORK/schema.json" && -n "$CURRENT" ]] && python3 "$RELEASE_PY" highwater "$WORK/current.json" >"$WORK/schema.json"
  pending=$(record_get pending.json); failure=$(record_get last-failure.json)
  {
    python3 "$RELEASE_PY" plan-production "$MANIFEST" --schema "$WORK/schema.json" ${CURRENT:+--current "$WORK/current.json"}
    echo
    [[ -n "$pending" ]] && echo "**Pending:** $(release_of "$pending") from an unfinished run blocks this deploy."
    [[ -n "$failure" ]] && echo "**Last failure:** \`$(python3 -c 'import json,sys; f=json.loads(sys.argv[1]); print(f["release"], "-", f["outcome"], "at", f["stage"], f["at"])' "$failure")\`"
    echo '**Schema check (release.py compat):**'; echo '```'
    python3 "$RELEASE_PY" compat "$MANIFEST" --schema "$WORK/schema.json" 2>&1 && compat_ok=true || compat_ok=false
    echo '```'
    echo '**Dependency and secret preflight:**'; echo '```'
    PREFLIGHT="${PREFLIGHT:-python3 $REPO/deploy/secrets/preflight.py $ENVIRONMENT --context $(kubectl config current-context)}"
    bash -c "$PREFLIGHT" 2>&1 && pre_ok=true || pre_ok=false
    echo '```'
    # The deploy applies this release's sealed secrets before its own preflight, so a secret
    # added by this release shows as missing here: a warning for the approver, not a block.
    [[ "$pre_ok" == true ]] || echo "**WARNING:** the preflight reports missing or failing prerequisites. The deploy repeats it after applying this release's sealed secrets and stops there if they are still missing."
    echo "compat=$compat_ok" >"$WORK/plan-result"
  } | tee "$WORK/plan.md"
  summary "$(cat "$WORK/plan.md")"
  [[ -n "${PLAN_OUT:-}" ]] && cp "$WORK/plan.md" "$PLAN_OUT"
  grep -q "compat=true" "$WORK/plan-result" && [[ -z "$pending" ]] \
    || die "the plan shows a blocking problem (above): approving this release would not deploy it"
  echo "plan: $RELEASE can be deployed to $NS (live: $LIVE_RELEASE)"
  exit 0
fi

stage "lock"
kubectl -n "$NS" get serviceaccount default >/dev/null 2>&1 \
  || die "namespace $NS does not exist or this identity cannot use it: an administrator creates it and the deployer's access (deploy/release/rbac, docs/cd.md)"
if kubectl -n "$NS" create configmap ems-deploy-lock --from-literal=release="$RELEASE" \
    --from-literal=holder="${RELEASE_RUN_URL:-$(whoami)@$(hostname)}" >/dev/null 2>"$WORK/lock.err"; then
  LOCKED=true
else
  grep -qiE "AlreadyExists|already exists" "$WORK/lock.err" || die "cannot take the deploy lock: $(cat "$WORK/lock.err")"
  die "another deploy holds $NS/ems-deploy-lock ($(kubectl -n "$NS" get configmap ems-deploy-lock -o jsonpath='{.data.release} by {.data.holder} since {.metadata.creationTimestamp}')). If that run is gone, delete the ConfigMap and retry."
fi
[[ -z "$(record_get pending.json)" ]] \
  || die "$NS/ems-release has a pending release ($(release_of "$(record_get pending.json)")) from a run that did not finish: confirm or abort it first (deploy.sh --abort)"
CURRENT=$(record_get current.json)
LIVE_RELEASE=$(release_of "$CURRENT")
echo "live release: $LIVE_RELEASE"
if [[ -n "$CURRENT" ]]; then
  # The frontend's asset service serves this release's static files and the live one's, so
  # pages of either build find their scripts while the frontend rolls (ems-frontend-assets).
  echo "$CURRENT" >"$WORK/live-current.json"
  python3 "$RELEASE_PY" render "$MANIFEST" "$WORK/release" --overlay "$OVERLAY" --previous "$WORK/live-current.json" >/dev/null
  kubectl kustomize "$WORK/release" >"$WORK/release.yaml" || die "the overlay does not render"
fi
summary "### ${ENVIRONMENT^} deploy: \`$RELEASE\`"$'\n\n'"Previous: \`$LIVE_RELEASE\`"

# --- 3b. Schema compatibility: can this release run on what the environment's schema has become?
stage "schema"
record_get schema.json >"$WORK/schema.json"
if [[ ! -s "$WORK/schema.json" && -n "$CURRENT" ]]; then  # a record from before schema.json existed
  echo "$CURRENT" >"$WORK/current.json"; python3 "$RELEASE_PY" highwater "$WORK/current.json" >"$WORK/schema.json"
fi
if ! python3 "$RELEASE_PY" compat "$MANIFEST" --schema "$WORK/schema.json" | tee "$WORK/compat.txt"; then
  die "release $RELEASE is incompatible with $NS's schema (above); nothing was changed"
fi

# --- 4. Sealed secrets and dependency preflight ------------------------------------------------
stage "preflight"
if [[ -d "$SECRETS_DIR" ]] && [[ -n "$(kubectl kustomize "$SECRETS_DIR" 2>/dev/null)" ]]; then
  kubectl kustomize "$SECRETS_DIR" | kubectl apply -f - >/dev/null || die "applying $SECRETS_DIR failed"
fi
PREFLIGHT="${PREFLIGHT:-python3 $REPO/deploy/secrets/preflight.py $ENVIRONMENT --context $(kubectl config current-context)}"
if ! bash -c "$PREFLIGHT"; then
  die "dependency preflight reports missing or failing prerequisites (MISSING/FAIL lines above); nothing was changed"
fi
SMOKE_MODE=()
if [[ -z "${EMS_SMOKE_EMAIL:-}" || -z "${EMS_SMOKE_PASSWORD:-}" ]]; then
  # The smoke account can only be registered once the environment runs: the very first deploy
  # into an empty environment may run the anonymous checks only, when asked to explicitly.
  if [[ "${SMOKE_BOOTSTRAP:-false}" == true && -z "$CURRENT" ]]; then
    SMOKE_MODE=(--anonymous-only)
    echo "SMOKE_BOOTSTRAP: first release in $NS, signed-in smoke checks skipped this once"
  else
    die "EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD are not set: the smoke account is a deploy prerequisite (docs/cd.md)"
  fi
fi

kubectl -n "$NS" get deployments -o json >"$WORK/live.json"

# --- 5. Migrations ----------------------------------------------------------------------------
if [[ "$ROLLBACK_MODE" == true ]]; then
  stage "migrations (skipped: a rollback keeps the newer schema; docs/postgres.md expand/contract)"
else
  stage "migrations"
  MIGRATED=true  # from here a failure records the schema these Jobs may have moved forward
  "$REPO/deploy/database/migrate.sh" "$WORK/release" \
    || die "a migration Job failed (its log is above); no Deployment was changed and $LIVE_RELEASE keeps serving"
fi

# --- 6. Ordered rollout -----------------------------------------------------------------------
stage "rollout"
for w in 1 2 3; do
  python3 "$RELEASE_PY" hold "$WORK/release.yaml" "$WORK/live.json" --wave "$w" | namespaced >"$WORK/wave-$w.yaml"
  changed=$(python3 - "$WORK/wave-$w.yaml" "$WORK/live.json" <<'EOF'
import json, sys, yaml
live = {d["metadata"]["name"]: d["spec"]["template"]["spec"]["containers"][0]["image"] for d in json.load(open(sys.argv[2]))["items"]}
docs = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d and d["kind"] == "Deployment"]
print(" ".join(d["metadata"]["name"] for d in docs if live.get(d["metadata"]["name"]) != d["spec"]["template"]["spec"]["containers"][0]["image"]))
EOF
)
  echo "wave $w: applying (new images: ${changed:-none})"
  APPLIED=true
  kubectl apply -f "$WORK/wave-$w.yaml" >/dev/null || die "kubectl apply failed in wave $w"
  rollout "$w" || die "wave $w did not become Ready within $ROLLOUT_TIMEOUT"
done
summary "Rollout: every wave Ready."

# --- 7. Smoke test ----------------------------------------------------------------------------
stage "smoke"
smoke_args=(--namespace "$NS" --base-url "${SMOKE_BASE_URL:-https://$PUBLIC_HOST}")
[[ -n "${SMOKE_RESOLVE:-}" ]] && smoke_args+=(--resolve "$SMOKE_RESOLVE")
[[ -n "${SMOKE_CACERT:-}" ]] && smoke_args+=(--cacert "$SMOKE_CACERT")
[[ "${SMOKE_OPS:-false}" == true ]] && smoke_args+=(--ops)
timeout "${SMOKE_TIMEOUT:-300}" python3 "$HERE/smoke.py" "$MANIFEST" "${smoke_args[@]}" "${SMOKE_MODE[@]}" | tee "$WORK/smoke.txt" \
  || die "smoke test failed or exceeded ${SMOKE_TIMEOUT:-300}s (FAIL lines above)"
summary $'\n```\n'"$(cat "$WORK/smoke.txt")"$'\n```'

# --- 8. Record ------------------------------------------------------------------------------
stage "record"
if [[ "${HOLD_RECORD:-false}" == true ]]; then
  # Checks that run elsewhere (the staging browser suite) decide: --confirm or --abort.
  python3 "$RELEASE_PY" highwater "$WORK/schema.json" "$MANIFEST" >"$WORK/schema-new.json"
  record_write pending.json="$MANIFEST" schema.json="$WORK/schema-new.json"
  APPLIED=false; MIGRATED=false; KEEP_LOCK=true
  echo "deployed $RELEASE, pending: the lock stays held until deploy.sh --confirm or --abort (live record: $LIVE_RELEASE)"
  summary "Deployed \`$RELEASE\` (pending confirmation; recorded release still \`$LIVE_RELEASE\`)."
  exit 0
fi
args=(current.json="$MANIFEST")
# After a rollback the release rolled back from is not healthy: no previous is kept (the
# history still has it). Redeploying the live release keeps its recorded previous one.
if [[ -n "$CURRENT" && "$ROLLBACK_MODE" == false && "$LIVE_RELEASE" != "$RELEASE" ]]; then
  echo "$CURRENT" >"$WORK/previous.json"; args+=(previous.json="$WORK/previous.json")
elif [[ "$ROLLBACK_MODE" == true ]]; then
  args+=(previous.json=-)
fi
python3 "$RELEASE_PY" highwater "$WORK/schema.json" "$MANIFEST" >"$WORK/schema-new.json"
history_add "$MANIFEST"
args+=(schema.json="$WORK/schema-new.json" history.json="$WORK/history.json")
[[ -n "${PROMOTION_FILE:-}" ]] && args+=(promotion.json="$PROMOTION_FILE")
record_write "${args[@]}"
APPLIED=false; MIGRATED=false
echo "deployed $RELEASE (previous healthy release: $LIVE_RELEASE)"
summary "Deployed \`$RELEASE\`; previous healthy release \`$LIVE_RELEASE\` kept for rollback."
