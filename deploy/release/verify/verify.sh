#!/usr/bin/env bash
# Local rehearsal of the build-once release pipeline (docs/cd.md).
#
#     deploy/release/verify/verify.sh [--keep]
#
# Runs the Release workflows' own step scripts (both repositories' .github/workflows/release.yml,
# extracted from the YAML, GitHub expressions supplied as the environment GitHub would set) on
# scratch clones of both repositories, against a throwaway registry standing in for GHCR
# (localhost:5001) and a kind cluster standing in for the development cluster:
#
#   A. build: frontend image; release 1 (every image); plan rules; release 2 (one service and a
#      migration, real tests); failed tests and a failed scan publish nothing; release 6 (a
#      gateway that cannot start); release 5 (a migration that fails on real data); pairing.
#   B. deploy, as the least-privileged deployer: first release, smoke account, release 2 (only
#      what changed rolls), failed migration and failed rollout leave the live release serving,
#      --rollback, the deploy lock.
#
# Needs docker, kind, kubectl, python3 + PyYAML, Maven, openssl and both checkouts (FRONTEND_DIR,
# default ../ems-frontend). Images: registry:3.1.5, aquasec/trivy:0.77.0, rhysd/actionlint:1.7.12,
# the test dependencies' images, and the Gateway API v1.7.0 CRDs in .work/ (sha256-checked).
# Touches nothing outside the kind cluster "ems-release", the registry container
# "ems-release-registry", the local Docker image store and .work/.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
FRONTEND_DIR="$(cd "${FRONTEND_DIR:-$REPO/../ems-frontend}" && pwd)"
WORK="$HERE/.work"
SRC="$WORK/src"        # scratch clone of ems-backend
FSRC="$WORK/frontend"  # scratch clone of ems-frontend
CLUSTER=ems-release
REGISTRY_CONTAINER=ems-release-registry
REGISTRY_IMAGE=registry:3.1.5@sha256:b16f50434f3fc0f545c4b340b166b0d80f229c027859729bff1407396d006586
ACTIONLINT_IMAGE=rhysd/actionlint:1.7.12@sha256:b1934ee5f1c509618f2508e6eb47ee0d3520686341fec936f3b79331f9315667
GATEWAY_API_SHA256=4e2602c4cbe1afbc394d86f4ac6522e1a5263b01133bba1e40a6d1a549e753a1
HOST=ems-development.verify.test
PORT=19443
KEEP=false
[[ "${1:-}" == "--keep" ]] && KEEP=true

export EMS_REGISTRY=localhost:5001/ems REGISTRY_INSECURE=localhost:5001
export TRIVY_CACHE_DIR="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}"
ADMIN_KUBECONFIG="$WORK/admin.kubeconfig"
DEPLOYER_KUBECONFIG="$WORK/deployer.kubeconfig"

PASS=0; FAIL=0
pass() { echo "  PASS  $*"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL  $*"; FAIL=$((FAIL + 1)); }
info() { echo "  INFO  $*"; }
step() { echo; echo "== $*"; }
ka() { KUBECONFIG="$ADMIN_KUBECONFIG" kubectl "$@"; }
kd() { KUBECONFIG="$DEPLOYER_KUBECONFIG" kubectl "$@"; }
rand() { head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }
STUB_PID=""
cleanup() {
  [[ -n "$STUB_PID" ]] && kill "$STUB_PID" 2>/dev/null || true
  if [[ "$KEEP" == false ]]; then
    kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true
    docker rm -f "$REGISTRY_CONTAINER" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT
mkdir -p "$WORK"
exec > >(tee "$WORK/verify.log") 2>&1

# --- workflow steps -------------------------------------------------------------------------
# ghstep WORKFLOW JOB STEP: the run: script of that step (by id or name), as GitHub runs it.
ghstep() {
  python3 - "$@" <<'EOF'
import sys, yaml
wf = yaml.safe_load(open(sys.argv[1]))
for s in wf["jobs"][sys.argv[2]]["steps"]:
    if sys.argv[3] in (s.get("id"), s.get("name")):
        print(s["run"]); break
else:
    sys.exit(f"no step {sys.argv[3]} in job {sys.argv[2]}")
EOF
}
# run_step DIR WORKFLOW JOB STEP [VAR=value ...]: run it in DIR with GitHub's default shell
# (bash -e), GITHUB_OUTPUT/STEP_SUMMARY files, and the workflow-level env.
run_step() {
  local dir=$1 wf=$2 job=$3 id=$4; shift 4
  local script; script=$(ghstep "$wf" "$job" "$id")
  local wfenv; wfenv=$(python3 -c 'import sys,yaml; [print(f"{k}={v}") for k,v in (yaml.safe_load(open(sys.argv[1])).get("env") or {}).items() if "${{" not in str(v)]' "$wf")
  : >"$WORK/github_output"
  (cd "$dir" && env $wfenv GITHUB_OUTPUT="$WORK/github_output" GITHUB_STEP_SUMMARY="$WORK/summary.md" \
     REGISTRY="$EMS_REGISTRY" "$@" bash -e -c "$script")
}
output() { grep "^$1=" "$WORK/github_output" | tail -1 | cut -d= -f2-; }
BWF="$SRC/.github/workflows/release.yml"
FWF="$FSRC/.github/workflows/release.yml"

commit() { # message -> new HEAD of the scratch backend
  git -C "$SRC" add -A
  git -C "$SRC" -c user.name=verify -c user.email=verify@ems.invalid commit -qm "$1"
  git -C "$SRC" rev-parse HEAD
}
resolve() { (cd "$SRC" && python3 deploy/release/release.py resolve "$1"); }
digest_of() { resolve "$EMS_REGISTRY/$1:${2:-development}" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d.get("digest",""))'; }

# release NAME PAIRING_SCENARIO [SKIP_TESTS]: the backend workflow's plan, build, contracts and
# manifest jobs for the scratch HEAD. Writes $WORK/NAME.manifest.json; returns non-zero where
# the workflow would stop. Artifacts are laid out as actions/download-artifact does.
release() {
  local name=$1 scenario=$2 skip=${3:-false} sha
  sha=$(git -C "$SRC" rev-parse HEAD)
  local art="$SRC/artifacts"; rm -rf "$art" "$SRC/out"; mkdir -p "$art/plan" "$art/build" "$art/contracts"
  cp "$WORK/github-$scenario.json" "$WORK/github.json"
  # plan job
  run_step "$SRC" "$BWF" plan plan GITHUB_SHA="$sha" >"$WORK/$name.plan.txt" || return 10
  REBUILD=$(output rebuild); ANY=$(output any)
  run_step "$SRC" "$BWF" plan frontend GITHUB_SHA="$sha" INPUT_SHA="" INPUT_DIGEST="" >/dev/null || return 11
  FRONTEND_REF=$(output ref); FRONTEND_SHA=$(output sha)
  run_step "$SRC" "$BWF" plan pair GITHUB_SHA="$sha" EVENT=push FRONTEND_SHA="$FRONTEND_SHA" \
    GITHUB_API_URL="http://127.0.0.1:18765" >/dev/null || return 12
  PAIRING=$(output status)
  cp "$SRC/plan.json" "$SRC/pairing.json" "$art/plan/"
  [[ "$PAIRING" == hold ]] && return 13
  # build job (only when something changed)
  if [[ "$ANY" == true ]]; then
    run_step "$SRC" "$BWF" build build.sh GITHUB_SHA="$sha" IMAGES="$REBUILD" SKIP_TESTS="$skip" \
      >"$WORK/$name.build.txt" 2>&1 || { cp -r "$SRC/out/." "$WORK/$name.out" 2>/dev/null || true; return 20; }
    cp -r "$SRC/out/built" "$SRC/out/evidence" "$art/build/"
  fi
  # contracts job: the frontend's node_modules come from FRONTEND_DIR (no npm ci here).
  rm -f "$SRC/.ems-frontend"; ln -s "$FSRC" "$SRC/.ems-frontend"
  local script; script=$(ghstep "$BWF" contracts "Contract checks" | sed 's/npm ci --no-audit --no-fund >\/dev\/null && //')
  (cd "$SRC" && env GITHUB_SHA="$sha" GITHUB_WORKSPACE="$SRC" FRONTEND_SHA="$FRONTEND_SHA" RUN_URL="local:verify.sh" \
     bash -e -c "$script") >"$WORK/$name.contracts.txt" 2>&1 || return 30
  cp "$SRC/contracts.json" "$art/contracts/"
  # manifest job
  run_step "$SRC" "$BWF" manifest assemble GITHUB_SHA="$sha" FRONTEND_REF="$FRONTEND_REF" FRONTEND_SHA="$FRONTEND_SHA" \
    RELEASE_RUN_URL="local:verify.sh/$name" RELEASE_EVENT=push >/dev/null 2>"$WORK/$name.assemble.txt" || return 40
  cp "$SRC/release-manifest.json" "$WORK/$name.manifest.json"
}
m() { python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(eval(sys.argv[2], {}, {"m": d}))' "$WORK/$1.manifest.json" "$2"; }

# ==============================================================================================
step "0. Static checks"
for wf in "$REPO/.github/workflows/release.yml" "$FRONTEND_DIR/.github/workflows/release.yml"; do
  if out=$(docker run --rm -v "$(dirname "$(dirname "$(dirname "$wf")")"):/repo" -w /repo "$ACTIONLINT_IMAGE" -no-color .github/workflows/release.yml 2>&1); then
    pass "actionlint: $(basename "$(dirname "$(dirname "$(dirname "$wf")")")")/.github/workflows/release.yml"
  else fail "actionlint $wf"; echo "$out"; fi
done
if "$REPO/deploy/k8s/overlays/validate.py" >/dev/null && ! "$REPO/deploy/k8s/overlays/validate.py" --deployable "$REPO/deploy/k8s/overlays/development" >"$WORK/dev-gate.txt" 2>&1 \
   && grep -q "not pinned by digest" "$WORK/dev-gate.txt"; then
  pass "the development overlay names GHCR and renders; unpinned, the deployable gate refuses it (no digests)"
else fail "development overlay structure / deployable gate"; cat "$WORK/dev-gate.txt"; fi

# ==============================================================================================
step "Scratch clones of both repositories (committed development + this change)"
rm -rf "$SRC" "$FSRC"
git clone -q "$REPO" "$SRC"
rsync -a --exclude .git --exclude target --exclude .work --exclude __pycache__ "$REPO/" "$SRC/"
printf 'plan.json\nfrontend.json\npairing.json\ncontracts.json\nrelease-manifest.json\nout/\nartifacts/\n.ems-frontend\n' >>"$SRC/.git/info/exclude"
B0=$(commit "release tooling under test")
git clone -q "$FRONTEND_DIR" "$FSRC"
# The frontend's working tree as it is (workflow, Dockerfile, packages), like the backend's.
rsync -a --delete --exclude .git --exclude node_modules --exclude .next --exclude test-results \
  --exclude playwright-report --exclude "/.env*" --exclude "*.pem" --exclude /out --exclude /coverage "$FRONTEND_DIR/" "$FSRC/"
git -C "$FSRC" add -A && git -C "$FSRC" -c user.name=verify -c user.email=verify@ems.invalid commit -qm "release workflow under test"
F0=$(git -C "$FSRC" rev-parse HEAD)
ln -sfn "$FRONTEND_DIR/node_modules" "$FSRC/node_modules"
echo "node_modules" >>"$FSRC/.git/info/exclude"
info "backend $B0, frontend $F0"

# GitHub API stub for the pairing rule: canned answers per scenario, keyed by request path.
cat >"$WORK/stub.py" <<'EOF'
import http.server, json, os
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        data = json.load(open(os.environ["STUB_FILE"]))
        body = data.get(self.path)
        self.send_response(200 if body is not None else 404)
        self.send_header("Content-Type", "application/json"); self.end_headers()
        self.wfile.write(json.dumps(body if body is not None else {"message": "Not Found"}).encode())
    def log_message(self, *a): pass
http.server.HTTPServer(("127.0.0.1", 18765), H).serve_forever()
EOF
STUB_FILE="$WORK/github.json" python3 "$WORK/stub.py" & STUB_PID=$!
scenario() { # name, backend sha, frontend sha, other-PR state (none|open|merged-in|merged-later)
  python3 - "$WORK/github-$1.json" "$2" "$3" "$4" <<'EOF'
import json, sys
out, b, f, state = sys.argv[1:]
pr = {"number": 101, "merged_at": "2026-12-27T10:00:00Z", "merge_commit_sha": b, "base": {"ref": "development"},
      "head": {"ref": "feat/cd-dev", "sha": "1" * 40}}
data = {f"/repos/Nipun-Bandara/ems-backend/commits/{b}/pulls": [pr]}
q = "/repos/Nipun-Bandara/ems-frontend/pulls?state=all&base=development&head=Nipun-Bandara%3Afeat/cd-dev"
twin = {"number": 41, "head": {"ref": "feat/cd-dev", "sha": "2" * 40}, "merge_commit_sha": "3" * 40,
        "merged_at": None if state == "open" else "2026-12-27T09:00:00Z"}
data[q] = [] if state == "none" else [twin]
data[f"/repos/Nipun-Bandara/ems-frontend/compare/{'3' * 40}...{f}"] = {"status": "behind" if state == "merged-later" else "ahead"}
json.dump(data, open(out, "w"))
EOF
}

# ==============================================================================================
step "Registry (standing in for GHCR)"
docker rm -f "$REGISTRY_CONTAINER" >/dev/null 2>&1 || true
docker run -d --name "$REGISTRY_CONTAINER" -p 127.0.0.1:5001:5000 "$REGISTRY_IMAGE" >/dev/null
for _ in $(seq 1 30); do curl -fs http://localhost:5001/v2/ >/dev/null && break; sleep 1; done
pass "registry up on localhost:5001"

# ==============================================================================================
step "A1. Frontend release job: build, scan, publish (ems-frontend workflow steps)"
if run_step "$FSRC" "$FWF" image build GITHUB_SHA="$F0" >"$WORK/frontend.build.txt" 2>&1 \
   && run_step "$FSRC" "$FWF" image scan GITHUB_SHA="$F0" TRIVY_CACHE_DIR="$TRIVY_CACHE_DIR" >"$WORK/frontend.scan.txt" 2>&1 \
   && run_step "$FSRC" "$FWF" image publish GITHUB_SHA="$F0" >"$WORK/frontend.publish.txt" 2>&1; then
  FRONTEND_DIGEST=$(output digest)
  labels=$(resolve "$EMS_REGISTRY/ems-frontend@$FRONTEND_DIGEST")
  if [[ "$(digest_of ems-frontend)" == "$FRONTEND_DIGEST" ]] && grep -q "\"org.opencontainers.image.revision\": \"$F0\"" <<<"$labels" \
     && grep -q "\"digest\": \"$FRONTEND_DIGEST\"" "$FSRC/frontend-image.json"; then
    pass "frontend image published as ${FRONTEND_DIGEST:0:19}, labelled with $F0, exported to frontend-image.json; scan passed against the baseline"
  else fail "frontend publish/labels"; echo "$labels"; fi
else fail "frontend release job"; tail -20 "$WORK"/frontend.*.txt; exit 1; fi

# ==============================================================================================
step "A2. Release 1: first development merge, every image"
scenario r1 "$B0" "$F0" none
if release r1 r1 true; then
  n=$(python3 -c 'import json; print(len(json.load(open("'"$SRC"'/plan.json"))["rebuild"]))')
  [[ $n == 11 ]] && pass "plan: all 11 backend images rebuilt (none published yet); the frontend comes from its own release" || fail "plan rebuilt $n"
  ok=true
  for img in $(m r1 '" ".join(m["images"])'); do
    d=$(m r1 "m['images']['$img']['digest']")
    [[ "$(digest_of "$img")" == "$d" ]] || ok=false
    [[ "$img" == ems-frontend ]] || [[ "$(digest_of "$img" "sha-$B0")" == "$d" ]] || ok=false
  done
  [[ "$ok" == true ]] && pass "manifest r1 names 12 images by digest; each is the registry's sha-<SHA> and development tag" || fail "r1 digests vs registry"
  [[ "$(m r1 'm["backend"]["sha"]')" == "$B0" && "$(m r1 'm["frontend"]["sha"]')" == "$F0" && "$(m r1 'm["images"]["ems-frontend"]["digest"]')" == "$FRONTEND_DIGEST" ]] \
    && pass "manifest r1 maps backend $B0 and frontend $F0 (digest ${FRONTEND_DIGEST:0:19})" || fail "r1 SHAs"
  [[ "$(m r1 'm["schemas"]["identity-service"]["flyway"]')" == 8 && "$(m r1 'm["evidence"]["contracts"]["result"]')" == passed \
     && "$(m r1 'm["evidence"]["contracts"]["frontend"]')" == "$F0" && "$(m r1 'len(m["evidence"]["scans"])')" == 11 ]] \
    && pass "manifest r1 records Flyway versions (identity V8, SQL and Java migrations), contract evidence for exactly this pair, and 11 scan results" \
    || fail "r1 schemas/evidence: $(m r1 'm["evidence"].get("contracts")')"
else fail "release 1 stopped at $? ($(ls "$WORK"/r1.*.txt))"; tail -30 "$WORK"/r1.build.txt 2>/dev/null; exit 1; fi

# ==============================================================================================
step "A3. Plan rules: what a merge rebuilds"
plan_for() { # commit message, file to touch -> rebuilt images (space-separated)
  local head; echo "# release plan probe" >>"$SRC/$2"; head=$(commit "$1")
  (cd "$SRC" && python3 deploy/release/release.py plan) | python3 -c 'import json,sys; print(" ".join(json.load(sys.stdin)["rebuild"]))'
  git -C "$SRC" reset -q --hard "$B0"
}
r=$(plan_for "docs only" docs/cd.md); [[ -z "$r" ]] && pass "a docs-only merge rebuilds nothing" || fail "docs-only rebuilt: $r"
r=$(plan_for "one service" employee-service/pom.xml); [[ "$r" == employee-service ]] && pass "an employee-service change rebuilds employee-service only" || fail "employee change rebuilt: $r"
r=$(plan_for "shared module" ems-common/pom.xml); [[ $(wc -w <<<"$r") == 11 ]] && pass "an ems-common change rebuilds all 11 services that depend on it" || fail "ems-common rebuilt: $r"
r=$(plan_for "reactor" pom.xml); [[ $(wc -w <<<"$r") == 11 ]] && pass "a root pom.xml change rebuilds every backend image" || fail "root pom rebuilt: $r"

# ==============================================================================================
step "A4. Release 2: identity-service with a new migration (real tests)"
mig=identity-service/src/main/resources/db/migration
printf -- '-- Release pipeline rehearsal (deploy/release/verify): an additive migration.\nCREATE TABLE release_check (id integer PRIMARY KEY);\n' >"$SRC/$mig/V9__release_check.sql"
B2=$(commit "identity: release_check table")
scenario r2 "$B2" "$F0" merged-in
if release r2 r2 false; then
  [[ "$REBUILD" == '["identity-service"]' ]] && pass "plan: identity-service only" || fail "plan r2: $REBUILD"
  carried=$(python3 - "$WORK/r1.manifest.json" "$WORK/r2.manifest.json" <<'EOF'
import json, sys
a, b = (json.load(open(p)) for p in sys.argv[1:])
same = [i for i in a["images"] if a["images"][i]["digest"] == b["images"][i]["digest"]]
print(len(same), b["images"]["identity-service"]["built"], b["images"]["identity-service"]["digest"] != a["images"]["identity-service"]["digest"])
EOF
)
  [[ "$carried" == "11 this release True" ]] && pass "manifest r2: identity built in this release, the other 11 carried over with release 1's digests" || fail "r2 carry: $carried"
  [[ "$(m r2 'm["evidence"]["tests"]["result"]')" == passed && "$(m r2 'm["evidence"]["tests"]["tests"] > 0')" == True ]] \
    && pass "tests ran: $(m r2 'm["evidence"]["tests"]["tests"]') tests, $(m r2 'm["evidence"]["tests"]["failures"]') failures (mvn verify -pl identity-service -am)" || fail "r2 tests evidence"
  [[ "$(m r2 'm["schemas"]["identity-service"]["flyway"]')" == 9 && "$(m r2 'm["pairing"]["status"]')" == paired \
     && "$(m r2 'm["pairing"]["tested"]["frontend"]')" == "$(printf 2%.0s {1..40})" ]] \
    && pass "manifest r2: identity schema V9; paired change names the tested combination (backend PR #101 head with frontend PR #41 head)" || fail "r2 schema/pairing"
else fail "release 2 stopped at $?"; tail -30 "$WORK/r2.build.txt" 2>/dev/null; fi

# ==============================================================================================
step "A5. Failed tests and failed scans publish nothing"
before=$(digest_of identity-service)
cat >"$SRC/identity-service/src/test/java/com/ems/identity_service/ReleaseGateProbeTest.java" <<'EOF'
package com.ems.identity_service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ReleaseGateProbeTest {
    @Test
    void failsOnPurpose() {
        assertEquals(1, 2, "release gate probe: a failing test must stop the release");
    }
}
EOF
commit "a failing test" >/dev/null
scenario r3 "$(git -C "$SRC" rev-parse HEAD)" "$F0" none
rc=0; release r3 r3 false || rc=$?
if [[ $rc == 20 ]] && grep -q "FAILED com.ems.identity_service.ReleaseGateProbeTest.failsOnPurpose" "$WORK/r3.build.txt" \
   && [[ "$(digest_of identity-service)" == "$before" && -z "$(digest_of identity-service "sha-$(git -C "$SRC" rev-parse HEAD)")" ]]; then
  pass "a failing test stops the build job, names the test, and publishes nothing (no manifest, no deploy)"
else fail "failing test: rc=$rc"; tail -15 "$WORK/r3.build.txt"; fi
git -C "$SRC" reset -q --hard "$B2"

printf '\n# Release gate probe: a component with known fixable vulnerabilities.\nCOPY --from=mailhog/mailhog:v1.0.1 /usr/local/bin/MailHog /opt/probe/MailHog\n' >>"$SRC/identity-service/Dockerfile"
B4=$(commit "a vulnerable component")
scenario r4 "$B4" "$F0" none
rc=0; release r4 r4 true || rc=$?
if [[ $rc == 20 ]] && grep -q "image scan failed for identity-service" "$WORK/r4.build.txt" && grep -qE "(CRITICAL|HIGH) .*fixed in" "$WORK/r4.build.txt" \
   && [[ "$(digest_of identity-service)" == "$before" && -z "$(digest_of identity-service "sha-$B4")" ]]; then
  pass "a scan finding outside the baseline stops the build, lists package and fixed version, and publishes nothing"
  info "$(grep -m1 -E "^  (CRITICAL|HIGH)" "$WORK/r4.build.txt")"
else fail "failing scan: rc=$rc"; tail -15 "$WORK/r4.build.txt"; fi
git -C "$SRC" reset -q --hard "$B2"

# ==============================================================================================
step "A6. Release 6 (gateway that cannot start) and release 5 (migration that fails on real data)"
printf '\n# Release gate probe: a gateway that exits at start.\nENTRYPOINT ["sh", "-c", "echo release probe: simulated startup failure; exit 1"]\n' >>"$SRC/api-gateway/Dockerfile"
B6=$(commit "a gateway that cannot start")
scenario r6 "$B6" "$F0" none
release r6 r6 true && [[ "$REBUILD" == '["api-gateway"]' ]] && pass "release 6 built: api-gateway only" || fail "release 6 build ($REBUILD)"
git -C "$SRC" reset -q --hard "$B2"
# Passes the migration tests (empty database), fails against development's existing users.
printf -- "-- Release pipeline rehearsal: fails on any existing user.\nALTER TABLE users ADD CONSTRAINT release_probe_no_users CHECK (username = '');\n" >"$SRC/$mig/V10__release_probe.sql"
B5=$(commit "a migration that fails on real data")
scenario r5 "$B5" "$F0" none
if release r5 r5 true; then
  [[ "$REBUILD" == *identity-service* && "$REBUILD" == *api-gateway* ]] \
    && pass "release 5 built: identity-service, and api-gateway again because its published image came from a commit outside this history" \
    || fail "release 5 plan: $REBUILD"
else fail "release 5 build"; fi
git -C "$SRC" reset -q --hard "$B2"

# ==============================================================================================
step "A7. Pairing rule (paired PRs across the two repositories)"
pair() { scenario p "$B2" "$F0" "$1"; cp "$WORK/github-p.json" "$WORK/github.json"
  (cd "$SRC" && GITHUB_API_URL=http://127.0.0.1:18765 python3 deploy/release/release.py pair --trigger backend --sha "$B2" --candidate "$F0") \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["status"], d.get("reason",""))'; }
[[ "$(pair none)" == "unpaired "* ]] && pass "no same-named frontend PR: unpaired" || fail "unpaired"
[[ "$(pair merged-in)" == "paired "* ]] && pass "paired PR merged and contained in the frontend image: paired" || fail "paired"
r=$(pair open); [[ "$r" == "hold "* ]] && pass "paired frontend PR still open: release held ($r)" || fail "open twin: $r"
r=$(pair merged-later); [[ "$r" == "hold "* ]] && pass "frontend image predates the paired merge: release held" || fail "stale twin: $r"
echo '{"status": "hold", "reason": "test"}' >"$WORK/hold.json"
if (cd "$SRC" && python3 deploy/release/release.py assemble --frontend-ref "$EMS_REGISTRY/ems-frontend@$FRONTEND_DIGEST" \
    --pairing "$WORK/hold.json" --out "$WORK/held.json" 2>"$WORK/held.txt"); then fail "assemble accepted a held pairing"
else grep -q "paired change not ready" "$WORK/held.txt" && pass "assemble refuses a held pairing" || fail "held: $(cat "$WORK/held.txt")"; fi
python3 - "$WORK/r2.manifest.json" "$WORK" <<'EOF'
import json, sys
m = json.load(open(sys.argv[1])); w = sys.argv[2]
a = json.loads(json.dumps(m)); a["images"]["api-gateway"]["image"] = a["images"]["api-gateway"]["image"].split("@")[0] + ":development"
b = json.loads(json.dumps(m)); del b["images"]["org-service"]
c = json.loads(json.dumps(m)); c["images"]["ems-frontend"]["source"]["sha"] = "f" * 40
for n, d in (("tag", a), ("missing", b), ("mismatch", c)):
    json.dump(d, open(f"{w}/bad-{n}.json", "w"))
EOF
bad=0; for n in tag missing mismatch; do (cd "$SRC" && python3 deploy/release/release.py validate "$WORK/bad-$n.json" >/dev/null 2>&1) && bad=1; done
[[ $bad == 0 ]] && pass "validate refuses a manifest with a tag instead of a digest, a missing image, or a frontend image from another SHA" || fail "validate accepted a bad manifest"

# ==============================================================================================
step "B. Cluster standing in for development"
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --wait 120s >/dev/null
kind get kubeconfig --name "$CLUSTER" >"$ADMIN_KUBECONFIG"; chmod 600 "$ADMIN_KUBECONFIG"
docker network connect kind "$REGISTRY_CONTAINER" 2>/dev/null || true
docker exec "$CLUSTER-control-plane" mkdir -p /etc/containerd/certs.d/localhost:5001
echo '[host."http://ems-release-registry:5000"]' | docker exec -i "$CLUSTER-control-plane" cp /dev/stdin /etc/containerd/certs.d/localhost:5001/hosts.toml
for img in traefik:v3.8.3 postgres:17 rabbitmq:4-management redis:7-alpine mailhog/mailhog:v1.0.1; do
  kind load docker-image --name "$CLUSTER" "$img" >/dev/null
done
echo "$GATEWAY_API_SHA256  $WORK/gateway-api-standard-install.yaml" | sha256sum -c --quiet
ka apply --server-side -f "$WORK/gateway-api-standard-install.yaml" >/dev/null
ka wait --for=condition=Established crd/gateways.gateway.networking.k8s.io crd/httproutes.gateway.networking.k8s.io --timeout=60s >/dev/null
ka apply -f "$REPO/deploy/k8s/overlays/verify/traefik.yaml" >/dev/null

# Test dependencies (development only), PostgreSQL with TLS.
grep -q '^migrator-password=' "$WORK/deps.env" 2>/dev/null || printf 'admin-password=%s\napp-password=%s\nmigrator-password=%s\nmq-password=%s\n' "$(rand)" "$(rand)" "$(rand)" "$(rand)" >"$WORK/deps.env"
dep() { grep "^$1=" "$WORK/deps.env" | cut -d= -f2; }
ka create namespace ems-test-deps --dry-run=client -o yaml | ka apply -f - >/dev/null
ka -n ems-test-deps create secret generic test-deps --from-literal=admin-password="$(dep admin-password)" --dry-run=client -o yaml | ka apply -f - >/dev/null
openssl x509 -checkend 3600 -noout -in "$WORK/pg.crt" >/dev/null 2>&1 || openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=postgres.ems-test-deps.svc.cluster.local" \
  -keyout "$WORK/pg.key" -out "$WORK/pg.crt" 2>/dev/null
ka -n ems-test-deps create secret tls postgres-tls --cert="$WORK/pg.crt" --key="$WORK/pg.key" --dry-run=client -o yaml | ka apply -f - >/dev/null
ka apply -f "$HERE/deps.yaml" >/dev/null
ka -n ems-test-deps wait --for=condition=Available deploy --all --timeout=600s >/dev/null
ka -n traefik wait --for=condition=Available deploy/traefik --timeout=300s >/dev/null
psql() { ka -n ems-test-deps exec deploy/postgres -- psql -q -U admin -d admin "$@"; }
# As deploy/database/provision.sh: per service, <svc>_migrator owns the database (migration Jobs
# only) and <svc>_app is the runtime login, granted data access by the migrations themselves.
for db in identity employee org leave timesheet claim recruitment engagement document notification; do
  for r in app migrator; do
    psql -c "DO \$\$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='${db}_$r') THEN CREATE ROLE ${db}_$r LOGIN; END IF; END\$\$; ALTER ROLE ${db}_$r PASSWORD '$(dep $r-password)';" >/dev/null
  done
  psql -tc "SELECT 1 FROM pg_database WHERE datname='${db}_db_dev'" | grep -q 1 || psql -c "CREATE DATABASE ${db}_db_dev OWNER ${db}_migrator" >/dev/null
done
ka -n ems-test-deps exec deploy/rabbitmq -- sh -c "rabbitmqctl -q add_vhost ems-development 2>/dev/null; \
  rabbitmqctl -q add_user ems_development '$(dep mq-password)' 2>/dev/null || rabbitmqctl -q change_password ems_development '$(dep mq-password)'; \
  rabbitmqctl -q set_permissions -p ems-development ems_development '.*' '.*' '.*'" >/dev/null
pass "cluster, Gateway API, Traefik, PostgreSQL (TLS), RabbitMQ, Redis and MailHog ready"

# Administrator bootstrap: guardrails, deployer identity and RBAC (deploy/release/rbac), and the
# environment's Secrets under their catalogued names, as Sealed Secrets would create them.
kubectl kustomize "$SRC/deploy/release/verify/app" | (cd "$SRC" && python3 deploy/release/release.py objects --admin -) | ka apply -f - >/dev/null
for ns in ems-development-postgres ems-development-rabbitmq; do ka create namespace "$ns" --dry-run=client -o yaml | ka apply -f - >/dev/null; done
ka -n ems-development create serviceaccount ems-deployer --dry-run=client -o yaml | ka apply -f - >/dev/null
python3 - "$SRC/deploy/release/rbac/deployer.yaml" <<'EOF' | ka apply -f - >/dev/null
import sys, yaml
docs = [d for d in yaml.safe_load_all(open(sys.argv[1])) if d]
for d in docs:
    if "subjects" in d:  # the GKE subject is a Google service account; here a ServiceAccount
        d["subjects"] = [{"kind": "ServiceAccount", "name": "ems-deployer", "namespace": "ems-development"}]
print(yaml.safe_dump_all(docs))
EOF
python3 - "$ADMIN_KUBECONFIG" "$(ka -n ems-development create token ems-deployer --duration=6h)" >"$DEPLOYER_KUBECONFIG" <<'EOF'
import sys, yaml
k = yaml.safe_load(open(sys.argv[1])); k["users"][0]["user"] = {"token": sys.argv[2]}
print(yaml.safe_dump(k))
EOF
chmod 600 "$DEPLOYER_KUBECONFIG"
NS=ems-development
secret() { ka -n "$NS" create secret generic "$@" --dry-run=client -o yaml | ka apply -f - >/dev/null; }
for svc in identity employee org leave timesheet claim recruitment engagement document notification; do
  secret "$svc-service-db" --from-literal=username="${svc}_app" --from-literal=password="$(dep app-password)"
  secret "$svc-service-db-migrator" --from-literal=username="${svc}_migrator" --from-literal=password="$(dep migrator-password)"
done
for svc in identity notification; do
  secret "$svc-rabbitmq" --from-literal=username=ems_development --from-literal=password="$(dep mq-password)"
done
secret ems-storage --from-literal=access-key=unused --from-literal=secret-key=unused
[[ -f "$WORK/jwt-private.pem" ]] || { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$WORK/jwt-private.pem" -pubout -out "$WORK/jwt-public.pem"; }
secret identity-jwt --from-file=jwt-private.pem="$WORK/jwt-private.pem" --from-file=jwt-public.pem="$WORK/jwt-public.pem"
(cd "$SRC/deploy/secrets" && python3 -c 'import json,sys; import seal; print(json.dumps({"keys": [seal.public_jwk(open(sys.argv[1],"rb").read())]}))' "$WORK/jwt-public.pem") >"$WORK/jwks.json"
ka -n "$NS" create configmap identity-jwks --from-file=jwks.json="$WORK/jwks.json" --dry-run=client -o yaml | ka apply -f - >/dev/null
openssl x509 -checkend 3600 -noout -in "$WORK/tls.crt" >/dev/null 2>&1 || openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=$HOST" -addext "subjectAltName=DNS:$HOST" \
  -keyout "$WORK/tls.key" -out "$WORK/tls.crt" 2>/dev/null
ka -n "$NS" create secret tls ems-tls --cert="$WORK/tls.crt" --key="$WORK/tls.key" --dry-run=client -o yaml | ka apply -f - >/dev/null
pass "administrator bootstrap: namespace guardrails, deployer ServiceAccount bound by deploy/release/rbac, catalogued Secrets"

# --- least privilege -----------------------------------------------------------------------
can() { kd auth can-i "$@" 2>/dev/null || true; }
lp="$(can create deployments -n $NS)$(can create jobs -n $NS)$(can create namespaces)$(can patch resourcequotas -n $NS)$(can get secrets -n kube-system)$(can create deployments -n ems-staging)$(can create rolebindings -n $NS)"
[[ "$lp" == "yesyesnonononono" ]] && pass "deployer can deploy and migrate in $NS only: no namespaces, quotas, RBAC, kube-system Secrets or staging" \
  || fail "deployer permissions: $lp (expected yes yes no no no no no)"

export OVERLAY="$SRC/deploy/release/verify/app" SECRETS_DIR="$SRC/deploy/secrets/development"
export SMOKE_BASE_URL="https://$HOST:$PORT" SMOKE_RESOLVE="$HOST:$PORT:127.0.0.1" SMOKE_CACERT="$WORK/tls.crt"
export ROLLOUT_TIMEOUT=300s MIGRATE_PARALLELISM=1
# This cluster's dependency preflight: the catalogued development Secrets the running services
# need, read as the deployer. (preflight.py development checks the committed overlay's real
# endpoints and Sealed Secrets, which this cluster does not have: see the INFO below.)
export PREFLIGHT='for s in identity-jwt identity-service-db notification-service-db identity-rabbitmq notification-rabbitmq ems-tls identity-service-db-migrator; do kubectl -n ems-development get secret "$s" >/dev/null 2>&1 || { echo "MISSING  Secret ems-development/$s"; exit 1; }; echo "OK       Secret ems-development/$s"; done'
deploy() { run_step "$SRC" "$BWF" deploy deploy.sh KUBECONFIG="$DEPLOYER_KUBECONFIG" GITHUB_SHA=x RELEASE_RUN_URL="local:verify.sh" "$@"; }
live_image() { ka -n "$NS" get deploy "$1" -o jsonpath='{.spec.template.spec.containers[0].image}'; }
pod_uids() { ka -n "$NS" get pods -l "app.kubernetes.io/name=$1" -o jsonpath='{.items[*].metadata.uid}'; }
record() { ka -n "$NS" get configmap ems-release -o "jsonpath={.data.${1//./\\.}}" 2>/dev/null | python3 -c 'import json,sys; t=sys.stdin.read(); print(json.loads(t)["release"] if t else "none")'; }

# ==============================================================================================
step "B1. Deploy prerequisites"
PREFLIGHT_REAL="python3 $SRC/deploy/secrets/preflight.py development --context kind-$CLUSTER --skip-endpoints"
if out=$(deploy PREFLIGHT="$PREFLIGHT_REAL" SMOKE_BOOTSTRAP=true 2>&1); then fail "the real development preflight passed on a cluster without its Secrets"
elif grep -q "DEPLOY FAILED at stage 'preflight'" <<<"$out" && grep -q "^MISSING" <<<"$out" && [[ -z "$(ka -n $NS get deploy -o name)" ]]; then
  pass "preflight.py development lists the missing prerequisites ($(grep -c '^MISSING' <<<"$out") MISSING) and the deploy stops before changing anything"
else fail "real preflight"; echo "$out" | tail -15; fi
cp "$WORK/r1.manifest.json" "$SRC/release-manifest.json"
if out=$(deploy 2>&1); then fail "deployed without a smoke account"
else grep -q "EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD are not set" <<<"$out" && pass "without a smoke account (and no SMOKE_BOOTSTRAP) the deploy stops at preflight" || { fail "smoke prerequisite"; echo "$out" | tail -5; }; fi
missing=$(run_step "$SRC" "$BWF" deploy Prerequisites 2>&1 || true)
grep -q "GCP_WORKLOAD_IDENTITY_PROVIDER.*EMS_SMOKE_PASSWORD" <<<"$missing" && pass "the deploy job names every missing environment variable and secret" || fail "workflow prerequisites: $missing"

# ==============================================================================================
step "B2. Release 1 to the empty environment (first deploy, smoke bootstrap)"
if deploy SMOKE_BOOTSTRAP=true >"$WORK/deploy-r1.txt" 2>&1; then
  pass "release 1 deployed: $(grep -c '^migrate: started' "$WORK/deploy-r1.txt") migration Jobs, three waves Ready, anonymous smoke passed"
else fail "deploy r1"; tail -40 "$WORK/deploy-r1.txt"; exit 1; fi
grep -q "PASS  ems-frontend: every ready pod runs" "$WORK/deploy-r1.txt" && grep -q "a wrong login through the BFF reaches identity" "$WORK/deploy-r1.txt" \
  && pass "smoke: running digests match the manifest; frontend BFF -> gateway -> identity answers" || fail "r1 smoke content"
[[ "$(record current.json)" == "$(m r1 'm["release"]')" && "$(record previous.json)" == none ]] && pass "ems-release records $(m r1 'm["release"]') as current" || fail "r1 record"

# The smoke account: registered once through the frontend, like any user (MailHog has the mail).
EMS_SMOKE_EMAIL="smoke-$(date +%s)@ems-verify.test"; EMS_SMOKE_PASSWORD="Smoke-$(rand)!9"
https() { local p=$1; shift; curl -s --cacert "$WORK/tls.crt" --resolve "$HOST:$PORT:127.0.0.1" "https://$HOST:$PORT$p" "$@"; }
code=$(https /api/auth/register -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMS_SMOKE_EMAIL\",\"username\":\"smoke$(date +%s)\",\"password\":\"$EMS_SMOKE_PASSWORD\"}")
token=""
for _ in $(seq 1 30); do
  token=$(ka -n ems-test-deps exec deploy/mailhog -- wget -qO- "http://127.0.0.1:8025/api/v2/search?kind=to&query=$EMS_SMOKE_EMAIL" 2>/dev/null | python3 -c '
import json, re, sys, quopri, urllib.parse
for m in json.load(sys.stdin).get("items", []):
    body = m["Content"]["Body"]
    if "quoted-printable" in "".join(m["Content"]["Headers"].get("Content-Transfer-Encoding", [""])).lower():
        body = quopri.decodestring(body.encode()).decode()
    t = re.search(r"token=([A-Za-z0-9_.~%-]+)", body)
    if t: print(urllib.parse.unquote(t.group(1))); break') || true
  [[ -n "$token" ]] && break; sleep 2
done
vcode=$(https "/api/auth/verify?token=$token" -o /dev/null -w '%{http_code}')
[[ "$code" == 201 && "$vcode" =~ ^20 ]] && pass "smoke account registered and verified through the deployed frontend" || fail "smoke account: register=$code verify=$vcode"
export EMS_SMOKE_EMAIL EMS_SMOKE_PASSWORD

uids_before="$(pod_uids api-gateway)|$(pod_uids identity-service)|$(pod_uids notification-service)|$(pod_uids ems-frontend)"
if deploy >"$WORK/deploy-r1b.txt" 2>&1 && grep -q "smoke: .* 0 failed" "$WORK/deploy-r1b.txt"; then
  [[ "$uids_before" == "$(pod_uids api-gateway)|$(pod_uids identity-service)|$(pod_uids notification-service)|$(pod_uids ems-frontend)" ]] \
    && pass "redeploying release 1 restarts nothing; full cookie smoke test passes ($(grep -c '^PASS' "$WORK/deploy-r1b.txt") checks)" || fail "redeploy restarted pods"
else fail "redeploy r1 with smoke account"; tail -25 "$WORK/deploy-r1b.txt"; fi
for c in "login through the BFF sets Secure HttpOnly SameSite=Lax" "refresh rotates the refresh cookie" "logout clears both cookies" "the logged-out refresh token is refused"; do
  grep -q "PASS  $c" "$WORK/deploy-r1b.txt" || fail "smoke check missing: $c"
done

# ==============================================================================================
step "B3. Release 2: only what changed rolls"
cp "$WORK/r2.manifest.json" "$SRC/release-manifest.json"
others="$(pod_uids api-gateway)|$(pod_uids notification-service)|$(pod_uids ems-frontend)"; id_before=$(pod_uids identity-service)
if deploy >"$WORK/deploy-r2.txt" 2>&1; then
  started=$(grep '^migrate: started' "$WORK/deploy-r2.txt" | wc -l)
  [[ $started == 1 ]] && grep -q "^migrate: started identity-service" "$WORK/deploy-r2.txt" && pass "one migration Job (identity-service), before any rollout" || fail "r2 migrations: $started"
  [[ "$others" == "$(pod_uids api-gateway)|$(pod_uids notification-service)|$(pod_uids ems-frontend)" && "$id_before" != "$(pod_uids identity-service)" ]] \
    && pass "identity-service rolled; api-gateway, notification-service and ems-frontend pods untouched" || fail "r2 restarted more than identity"
  [[ "$(ka -n ems-test-deps exec deploy/postgres -- psql -U admin -d identity_db_dev -tAc "SELECT max(version::int) FROM flyway_schema_history WHERE success")" == 9 ]] && pass "identity schema at V9, as the manifest says" || fail "schema version"
  grep -q "smoke: .* 0 failed" "$WORK/deploy-r2.txt" && pass "smoke passes on release 2" || fail "r2 smoke"
  [[ "$(record current.json)" == "$(m r2 'm["release"]')" && "$(record previous.json)" == "$(m r1 'm["release"]')" ]] && pass "record: current release 2, previous release 1" || fail "r2 record"
else fail "deploy r2"; tail -40 "$WORK/deploy-r2.txt"; fi
python3 - "$WORK/r2.manifest.json" <<'EOF' >"$WORK/r2-live.txt"
import json, subprocess, sys
m = json.load(open(sys.argv[1]))
for name, e in m["images"].items():
    out = subprocess.run(["kubectl", "-n", "ems-development", "get", "deploy", name, "-o", "jsonpath={.spec.template.spec.containers[0].image}"],
                         capture_output=True, text=True).stdout
    print("ok" if out == e["image"] else f"MISMATCH {name} {out}")
EOF
[[ "$(sort -u "$WORK/r2-live.txt")" == ok ]] && pass "all 12 Deployments run exactly release 2's digests (backend $(m r2 'm["backend"]["sha"][:12]'), frontend $(m r2 'm["frontend"]["sha"][:12]'))" || fail "$(grep MISMATCH "$WORK/r2-live.txt")"

# ==============================================================================================
step "B4. Failed migration: nothing rolls"
cp "$WORK/r5.manifest.json" "$SRC/release-manifest.json"
before_img="$(live_image identity-service)|$(live_image api-gateway)"
if deploy >"$WORK/deploy-r5.txt" 2>&1; then fail "release 5 deployed despite its migration"
else
  grep -q "DEPLOY FAILED at stage 'migrations'" "$WORK/deploy-r5.txt" && grep -q "release_probe_no_users" "$WORK/deploy-r5.txt" \
    && pass "deploy stops at migrations and shows the failing statement from the Job log" || { fail "r5 failure reason"; tail -20 "$WORK/deploy-r5.txt"; }
  [[ "$before_img" == "$(live_image identity-service)|$(live_image api-gateway)" && "$(record current.json)" == "$(m r2 'm["release"]')" ]] \
    && pass "no Deployment changed; release 2 still serving and recorded" || fail "r5 changed the live release"
  [[ -z "$(ka -n $NS get configmap ems-deploy-lock -o name 2>/dev/null)" ]] && pass "deploy lock released after the failure" || fail "lock left behind"
fi

# ==============================================================================================
step "B5. Failed rollout: the live release is restored"
cp "$WORK/r6.manifest.json" "$SRC/release-manifest.json"
if deploy ROLLOUT_TIMEOUT=90s >"$WORK/deploy-r6.txt" 2>&1; then fail "release 6 deployed a gateway that cannot start"
else
  grep -q "DEPLOY FAILED at stage 'rollout'" "$WORK/deploy-r6.txt" && grep -q "simulated startup failure" "$WORK/deploy-r6.txt" \
    && pass "wave 2 (api-gateway) not Ready: deploy fails and prints the pod's log" || { fail "r6 failure output"; tail -25 "$WORK/deploy-r6.txt"; }
  [[ "$(live_image api-gateway)" == "$(m r2 "m['images']['api-gateway']['image']")" && "$(live_image ems-frontend)" == "$(m r2 "m['images']['ems-frontend']['image']")" ]] \
    && grep -q "restored $(m r2 'm["release"]')" "$WORK/deploy-r6.txt" \
    && pass "release 2 restored automatically; the frontend (wave 3) was never touched" || fail "r6 restore"
  ka -n "$NS" rollout status deploy/api-gateway --timeout=180s >/dev/null && (cd "$SRC" && KUBECONFIG="$DEPLOYER_KUBECONFIG" python3 deploy/release/smoke.py "$WORK/r2.manifest.json" \
    --namespace "$NS" --base-url "$SMOKE_BASE_URL" --resolve "$SMOKE_RESOLVE" --cacert "$SMOKE_CACERT" >"$WORK/smoke-after-r6.txt") \
    && pass "after the restore, release 2 passes the smoke test again" || fail "smoke after restore"
fi

# ==============================================================================================
step "B6. Rollback to the previous healthy release, then forward again"
if (cd "$SRC" && KUBECONFIG="$DEPLOYER_KUBECONFIG" deploy/release/deploy.sh --rollback) >"$WORK/rollback.txt" 2>&1; then
  [[ "$(live_image identity-service)" == "$(m r1 "m['images']['identity-service']['image']")" && "$(record current.json)" == "$(m r1 'm["release"]')" ]] \
    && grep -q "migrations (skipped" "$WORK/rollback.txt" && grep -q "smoke: .* 0 failed" "$WORK/rollback.txt" \
    && pass "--rollback redeploys release 1 (no migrations; schema stays V9, expand/contract) and its smoke test passes" || fail "rollback content"
else fail "rollback"; tail -25 "$WORK/rollback.txt"; fi
cp "$WORK/r2.manifest.json" "$SRC/release-manifest.json"
deploy >"$WORK/deploy-r2b.txt" 2>&1 && [[ "$(record current.json)" == "$(m r2 'm["release"]')" ]] && pass "release 2 deployed again" || fail "redeploy r2"

# ==============================================================================================
step "B7. One deploy at a time"
ka -n "$NS" create configmap ems-deploy-lock --from-literal=release=other --from-literal=holder=another-run >/dev/null
if out=$(deploy 2>&1); then fail "deployed while locked"
else grep -q "another deploy holds ems-development/ems-deploy-lock (other by another-run" <<<"$out" && pass "a second deploy is refused while one holds the lock, naming the holder" || { fail "lock message"; echo "$out" | tail -3; }; fi
[[ -n "$(ka -n $NS get configmap ems-deploy-lock -o name)" ]] && pass "the refused deploy leaves the other run's lock alone" || fail "lock removed by the refused run"
ka -n "$NS" delete configmap ems-deploy-lock >/dev/null

# ==============================================================================================
step "Leak check"
if grep -rqF "$EMS_SMOKE_PASSWORD" "$WORK"/*.txt "$WORK/summary.md" "$WORK"/*.manifest.json "$WORK/verify.log" 2>/dev/null; then fail "the smoke password appears in output"
else pass "the smoke account's password appears in no output, summary or manifest"; fi

echo
echo "== $PASS passed, $FAIL failed"
[[ $FAIL -eq 0 ]]
