#!/usr/bin/env bash
# Deploy one release manifest to the development environment (docs/cd.md).
#
#     deploy/release/deploy.sh MANIFEST        deploy that release
#     deploy/release/deploy.sh --rollback      redeploy the previous healthy release (no migrations)
#
# Stages, each of which stops the deploy with a clear message and leaves the running release in
# place: manifest check -> environment lock -> render pinned to the manifest's digests ->
# sealed secrets -> dependency preflight -> migration Jobs (deploy/database/migrate.sh) ->
# ordered rollout (wave 1 domain services, wave 2 api-gateway, wave 3 ems-frontend; a later
# wave keeps its live image until the earlier ones are Ready) -> smoke test (smoke.py) ->
# record. A failure during rollout or smoke re-applies the release that was live before.
#
# kubectl's current context is the target. The namespace is the render's; it, and every other
# guardrail (ResourceQuota, LimitRange), is applied by an administrator (deploy/release/rbac),
# never by this script.
#
# Environment:
#   OVERLAY          overlay to pin (default deploy/k8s/overlays/development)
#   SECRETS_DIR      sealed secrets applied first (default deploy/secrets/development)
#   PREFLIGHT        dependency preflight command (default: deploy/secrets/preflight.py
#                    development --context <current context>)
#   SMOKE_BASE_URL   default https://<PUBLIC_HOST of the render>; SMOKE_RESOLVE, SMOKE_CACERT
#                    pass through to smoke.py, as do EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD
#   SMOKE_BOOTSTRAP  true: allowed only for the first release in an empty environment, which
#                    has no smoke account yet; runs the anonymous smoke checks only
#   ROLLOUT_TIMEOUT  per Deployment (default 600s)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
OVERLAY="${OVERLAY:-$REPO/deploy/k8s/overlays/development}"
SECRETS_DIR="${SECRETS_DIR:-$REPO/deploy/secrets/development}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
RELEASE_PY="$HERE/release.py"
WORK=$(mktemp -d)
STAGE=start
ROLLBACK_MODE=false
APPLIED=false

case "${1:-}" in
  --rollback) ROLLBACK_MODE=true ;;
  ""|-h|--help) sed -n '2,5p' "$0" >&2; exit 2 ;;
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

restore_live() { # re-apply the release that was live when this deploy started
  if [[ -z "${CURRENT:-}" || "$ROLLBACK_MODE" == true ]]; then
    echo "no earlier healthy release to restore: what was applied stays for inspection" >&2
    return
  fi
  echo "$CURRENT" >"$WORK/live-release.json"
  echo; echo "== restoring $LIVE_RELEASE"
  python3 "$RELEASE_PY" render "$WORK/live-release.json" "$WORK/live-release" --overlay "$OVERLAY" >/dev/null
  kubectl kustomize "$WORK/live-release" | namespaced | kubectl apply -f - >/dev/null
  local w ok=true
  for w in 1 2 3; do MANIFEST="$WORK/live-release.json" rollout "$w" || ok=false; done
  if [[ "$ok" == true ]]; then
    echo "restored $LIVE_RELEASE: every Deployment is Ready again" >&2
    summary "Restored \`$LIVE_RELEASE\`."
  else
    echo "restoring $LIVE_RELEASE did not become Ready either: investigate now" >&2
  fi
}

on_exit() {
  local rc=$?
  if [[ $rc -ne 0 && "$APPLIED" == true ]]; then
    restore_live || true
  fi
  [[ -n "${NS:-}" && "${LOCKED:-false}" == true ]] && kubectl -n "$NS" delete configmap ems-deploy-lock --ignore-not-found >/dev/null 2>&1
  rm -rf "$WORK"
  exit $rc
}
trap on_exit EXIT

# --- 1. Manifest --------------------------------------------------------------------------
stage "manifest"
if [[ "$ROLLBACK_MODE" == true ]]; then
  NS=$(kubectl kustomize "$OVERLAY" | python3 -c 'import sys,yaml; print([d["metadata"]["name"] for d in yaml.safe_load_all(sys.stdin) if d and d["kind"]=="Namespace"][0])')
  record_get previous.json >"$WORK/manifest.json"
  [[ -s "$WORK/manifest.json" ]] || die "no previous release is recorded in $NS/ems-release"
  MANIFEST="$WORK/manifest.json"
fi
python3 "$RELEASE_PY" validate "$MANIFEST" || die "the release manifest is invalid (see above)"
RELEASE=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["release"])' "$MANIFEST")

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
CURRENT=$(record_get current.json)
LIVE_RELEASE=$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["release"] if sys.argv[1] else "none")' "$CURRENT")
echo "live release: $LIVE_RELEASE"
summary "### Development deploy: \`$RELEASE\`"$'\n\n'"Previous: \`$LIVE_RELEASE\`"

# --- 4. Sealed secrets and dependency preflight ------------------------------------------------
stage "preflight"
if [[ -d "$SECRETS_DIR" ]] && [[ -n "$(kubectl kustomize "$SECRETS_DIR" 2>/dev/null)" ]]; then
  kubectl kustomize "$SECRETS_DIR" | kubectl apply -f - >/dev/null || die "applying $SECRETS_DIR failed"
fi
PREFLIGHT="${PREFLIGHT:-python3 $REPO/deploy/secrets/preflight.py development --context $(kubectl config current-context)}"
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
python3 "$HERE/smoke.py" "$MANIFEST" "${smoke_args[@]}" "${SMOKE_MODE[@]}" | tee "$WORK/smoke.txt" \
  || die "smoke test failed (FAIL lines above)"
summary $'\n```\n'"$(cat "$WORK/smoke.txt")"$'\n```'

# --- 8. Record ------------------------------------------------------------------------------
stage "record"
args=(--from-file=current.json="$MANIFEST")
# After a rollback the release rolled back from is not healthy: no previous is kept.
# Redeploying the live release keeps its recorded previous one.
if [[ -n "$CURRENT" && "$ROLLBACK_MODE" == false ]]; then
  if [[ "$LIVE_RELEASE" == "$RELEASE" ]]; then record_get previous.json >"$WORK/previous.json"; else echo "$CURRENT" >"$WORK/previous.json"; fi
  [[ -s "$WORK/previous.json" ]] && args+=(--from-file=previous.json="$WORK/previous.json")
fi
kubectl -n "$NS" create configmap ems-release "${args[@]}" --dry-run=client -o yaml \
  | kubectl label --local -f - app.kubernetes.io/part-of=ems -o yaml | kubectl apply -f - >/dev/null
APPLIED=false
echo "deployed $RELEASE (previous healthy release: $LIVE_RELEASE)"
summary "Deployed \`$RELEASE\`; previous healthy release \`$LIVE_RELEASE\` kept for rollback."
