#!/usr/bin/env bash
# Production release rehearsal on a disposable, production-like cluster (docs/release-runbook.md,
# "Rehearsal"). Never touches a real environment.
#
#     deploy/release/verify/production.sh [--keep]
#
# The production overlay (namespace ems-production, two replicas of identity-service and
# ems-frontend, PodDisruptionBudgets, GHCR names) through the test layer app-production, on a
# kind cluster with throwaway dependencies, deployed by deploy/release/deploy.sh exactly as the
# Production workflow's deploy job runs it (ENVIRONMENT=production, APPROVAL_FILE, SMOKE_OPS),
# with real images built by earlier pipeline runs (verify.sh) and pushed to a scratch registry:
#
#   release 1  backend 70ccef9 (11 images), frontend ffc3c70 (Next 16.2.4)
#   release 2  backend 5b5048b (identity-service rebuilt: Flyway V9, expand only; the rest
#              carried over from 70ccef9), frontend 917982c (Next 16.4.6, no chunk in common)
#
#   P1 the read-only release reader sees the plan and can change nothing
#   P2 no approval, no deploy; an approved deploy runs the exact manifest digests
#   P3 a bad readiness probe on release 2 halts the rollout, restores release 1's exact pod
#      templates (Kubernetes revisions), and records a failure, not a release
#   P4 release 2: rolling update; no page misses a script while two frontend builds run (the
#      asset service, deploy/k8s/base/ems-frontend-assets, serves both builds' static files)
#   P5 operator rollback to release 1 (deploy.sh --rollback): cookies, refresh, navigation,
#      static assets, a real browser login; then release 2 again
#
# Needs docker, kind (node image kindest/node for kind's version), kubectl, python3 + PyYAML,
# openssl, the images above in the local Docker store (localhost:5001/ems/...), the Gateway API
# v1.7.0 CRDs in .work/ (sha256-checked), and ems-frontend's node_modules with Playwright's
# Chromium for the browser check. Touches nothing outside the kind cluster "ems-release", the
# registry container "ems-release-registry" and .work/ (the scratch clone .work/src is read only).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
FRONTEND_DIR="$(cd "${FRONTEND_DIR:-$REPO/../ems-frontend}" && pwd)"
WORK="$HERE/.work"
SRC="$WORK/prod-src"   # scratch clone: the commits the images were built from + this change
CLUSTER=ems-release
REGISTRY_CONTAINER=ems-release-registry
REGISTRY_IMAGE=registry:3.1.5@sha256:b16f50434f3fc0f545c4b340b166b0d80f229c027859729bff1407396d006586
GATEWAY_API_SHA256=4e2602c4cbe1afbc394d86f4ac6522e1a5263b01133bba1e40a6d1a549e753a1
HOST=ems-production.verify.test
PORT=19443
NS=ems-production
B1=70ccef9d83667d79c6c88993851e35a0bff9de05
B2=5b5048be8a5229daaf1fc4d3ab20c846eca58ac8
F1=ffc3c70865ba19bbbf402cea5324ac78d7484944
F2=917982c75d06cc62ae6ebc8b8fb08e85e6d19b7f
KEEP=false
[[ "${1:-}" == "--keep" ]] && KEEP=true

export EMS_REGISTRY=localhost:5001/ems REGISTRY_INSECURE=localhost:5001
ADMIN_KUBECONFIG="$WORK/admin.kubeconfig"
DEPLOYER_KUBECONFIG="$WORK/deployer.kubeconfig"
READER_KUBECONFIG="$WORK/reader.kubeconfig"

PASS=0; FAIL=0
pass() { echo "  PASS  $*"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL  $*"; FAIL=$((FAIL + 1)); }
info() { echo "  INFO  $*"; }
step() { echo; echo "== $*   [$(date +%H:%M:%S)]"; }
ka() { KUBECONFIG="$ADMIN_KUBECONFIG" kubectl "$@"; }
kd() { KUBECONFIG="$DEPLOYER_KUBECONFIG" kubectl "$@"; }
kr() { KUBECONFIG="$READER_KUBECONFIG" kubectl "$@"; }
rand() { head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }
PROBES=()
cleanup() {
  for p in "${PROBES[@]}"; do kill "$p" 2>/dev/null || true; done
  if [[ "$KEEP" == false ]]; then
    kind delete cluster --name "$CLUSTER" --kubeconfig "$ADMIN_KUBECONFIG" >/dev/null 2>&1 || true
    docker rm -f "$REGISTRY_CONTAINER" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT
mkdir -p "$WORK"
exec > >(tee "$WORK/production.log") 2>&1

# ==============================================================================================
step "Prerequisites"
for c in docker kind kubectl python3 openssl curl node; do command -v "$c" >/dev/null || { echo "missing: $c"; exit 2; }; done
echo "$GATEWAY_API_SHA256  $WORK/gateway-api-standard-install.yaml" | sha256sum -c --quiet \
  || { echo "missing: $WORK/gateway-api-standard-install.yaml (Gateway API v1.7.0 standard-install.yaml)"; exit 2; }
for ref in "identity-service:sha-$B2" "ems-frontend:sha-$F1" "ems-frontend:sha-$F2" \
           $(for i in api-gateway identity-service employee-service org-service leave-service timesheet-service claim-service \
                      recruitment-service engagement-service document-service notification-service; do echo "$i:sha-$B1"; done); do
  docker image inspect "$EMS_REGISTRY/$ref" >/dev/null 2>&1 || { echo "missing image: $EMS_REGISTRY/$ref (built by verify.sh)"; exit 2; }
done
git -C "$WORK/src" cat-file -e "$B2^{commit}" 2>/dev/null || { echo "missing: $WORK/src with commits $B1 and $B2 (verify.sh's scratch clone)"; exit 2; }
pass "images of both releases, Gateway API CRDs and the scratch history are present"

# Scratch clone: release 1's and release 2's commits (the images' sources) for the schema
# history, with this change's deploy/ tooling and overlays on top (uncommitted).
rm -rf "$SRC"
git clone -q "$WORK/src" "$SRC"
git -C "$SRC" checkout -q "$B2"
rsync -a --delete --exclude .work --exclude __pycache__ "$REPO/deploy/" "$SRC/deploy/"
rsync -a "$REPO/.github/" "$SRC/.github/"

# ==============================================================================================
step "Registry (standing in for GHCR) and the two release manifests"
docker rm -f "$REGISTRY_CONTAINER" >/dev/null 2>&1 || true
docker run -d --name "$REGISTRY_CONTAINER" -p 127.0.0.1:5001:5000 "$REGISTRY_IMAGE" >/dev/null
for _ in $(seq 1 20); do curl -sf http://127.0.0.1:5001/v2/ >/dev/null && break; sleep 0.5; done
for ref in "identity-service:sha-$B2" "ems-frontend:sha-$F1" "ems-frontend:sha-$F2" \
           $(for i in api-gateway identity-service employee-service org-service leave-service timesheet-service claim-service \
                      recruitment-service engagement-service document-service notification-service; do echo "$i:sha-$B1"; done); do
  docker push -q "$EMS_REGISTRY/$ref" >/dev/null
done
# The manifests as the development pipeline assembles them: every image by digest with the
# commit it was built from (OCI revision label), schemas from the backend commit.
(cd "$SRC" && python3 - "$WORK" "$B1" "$F1" "$B2" "$F2" <<'EOF'
import json, sys
sys.path.insert(0, "deploy/release")
import release as r
work, b1, f1, b2, f2 = sys.argv[1:]
def manifest(name, backend, frontend, rebuilt):
    images = {}
    for image, info in r.CONFIG["images"].items():
        tag = f"sha-{frontend}" if info["repository"] == "frontend" else f"sha-{backend if image in rebuilt else b1}"
        repo, digest, labels = r.resolve(f"{r.registry()}/{image}:{tag}")
        images[image] = {"image": f"{repo}@{digest}", "digest": digest,
                         "built": "frontend release" if info["repository"] == "frontend" else ("this release" if image in rebuilt else "carried over"),
                         "source": {"repository": r.CONFIG["repositories"][info["repository"]], "sha": labels.get(r.REVISION)}}
    m = {"schema": r.SCHEMA, "release": f"{backend[:12]}-{frontend[:12]}", "created": "2026-12-31T00:00:00Z",
         "trigger": {"run": f"local:production.sh/{name}", "event": "rehearsal"},
         "backend": {"repository": r.CONFIG["repositories"]["backend"], "sha": backend},
         "frontend": {"repository": r.CONFIG["repositories"]["frontend"], "sha": images["ems-frontend"]["source"]["sha"]},
         "pairing": {"status": "unpaired"}, "images": images, "schemas": r.schemas(backend), "evidence": {}}
    problems = r.check(m)
    assert not problems, problems
    json.dump(m, open(f"{work}/{name}.manifest.json", "w"), indent=2)
    print(f"{name}: {m['release']} (identity schema V{m['schemas']['identity-service']['flyway']})")
manifest("p1", b1, f1, set(r.CONFIG["images"]))
manifest("p2", b2, f2, {"identity-service"})
EOF
)
m() { python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); print(eval(sys.argv[2], {}, {"m": d}))' "$WORK/$1.manifest.json" "$2"; }
R1=$(m p1 'm["release"]'); R2=$(m p2 'm["release"]')
[[ "$(m p1 'm["frontend"]["sha"]')" == "$F1" && "$(m p2 'm["frontend"]["sha"]')" == "$F2" && "$(m p2 'm["images"]["api-gateway"]["source"]["sha"]')" == "$B1" ]] \
  && pass "manifests: $R1 and $R2, every image by digest and source commit" || fail "manifests"

# ==============================================================================================
step "Disposable production-like cluster"
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --kubeconfig "$ADMIN_KUBECONFIG" --wait 120s >/dev/null
kind get kubeconfig --name "$CLUSTER" >"$ADMIN_KUBECONFIG"; chmod 600 "$ADMIN_KUBECONFIG"
docker network connect kind "$REGISTRY_CONTAINER" 2>/dev/null || true
docker exec "$CLUSTER-control-plane" mkdir -p /etc/containerd/certs.d/localhost:5001
echo '[host."http://ems-release-registry:5000"]' | docker exec -i "$CLUSTER-control-plane" cp /dev/stdin /etc/containerd/certs.d/localhost:5001/hosts.toml
for img in traefik:v3.8.3 postgres:17 rabbitmq:4-management redis:7-alpine mailhog/mailhog:v1.0.1; do
  kind load docker-image --name "$CLUSTER" "$img" >/dev/null
done
ka apply --server-side -f "$WORK/gateway-api-standard-install.yaml" >/dev/null
ka wait --for=condition=Established crd/gateways.gateway.networking.k8s.io crd/httproutes.gateway.networking.k8s.io --timeout=60s >/dev/null
ka apply -f "$REPO/deploy/k8s/overlays/verify/traefik.yaml" >/dev/null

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
for db in identity employee org leave timesheet claim recruitment engagement document notification; do
  for r in app migrator; do
    psql -c "DO \$\$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='${db}_$r') THEN CREATE ROLE ${db}_$r LOGIN; END IF; END\$\$; ALTER ROLE ${db}_$r PASSWORD '$(dep $r-password)';" >/dev/null
  done
  psql -tc "SELECT 1 FROM pg_database WHERE datname='${db}_db_prod'" | grep -q 1 || psql -c "CREATE DATABASE ${db}_db_prod OWNER ${db}_migrator" >/dev/null
done
ka -n ems-test-deps exec deploy/rabbitmq -- sh -c "rabbitmqctl -q add_vhost ems-production 2>/dev/null; \
  rabbitmqctl -q add_user ems_production '$(dep mq-password)' 2>/dev/null || rabbitmqctl -q change_password ems_production '$(dep mq-password)'; \
  rabbitmqctl -q set_permissions -p ems-production ems_production '.*' '.*' '.*'" >/dev/null
pass "cluster, Gateway API, Traefik, PostgreSQL (<service>_db_prod), RabbitMQ (vhost ems-production), Redis, MailHog"

# Administrator bootstrap: guardrails; the production deployer (rbac/deployer.yaml with the
# production names) and the release reader (rbac/production-reader.yaml), each a ServiceAccount
# here instead of a Google service account; Secrets under their catalogued names.
kubectl kustomize "$SRC/deploy/release/verify/app-production" | (cd "$SRC" && python3 deploy/release/release.py objects --admin -) | ka apply -f - >/dev/null
for ns in ems-production-postgres ems-production-rabbitmq; do ka create namespace "$ns" --dry-run=client -o yaml | ka apply -f - >/dev/null; done
for sa in ems-deployer ems-release-reader; do ka -n "$NS" create serviceaccount "$sa" --dry-run=client -o yaml | ka apply -f - >/dev/null; done
python3 - "$SRC/deploy/release/rbac/deployer.yaml" "$SRC/deploy/release/rbac/production-reader.yaml" <<'EOF' | ka apply -f - >/dev/null
import sys, yaml
out = []
for path, sa in ((sys.argv[1], "ems-deployer"), (sys.argv[2], "ems-release-reader")):
    for d in (d for d in yaml.safe_load_all(open(path)) if d):
        text = yaml.safe_dump(d).replace("ems-development", "ems-production").replace("-development-", "-production-")
        d = yaml.safe_load(text)
        if "subjects" in d:
            d["subjects"] = [{"kind": "ServiceAccount", "name": sa, "namespace": "ems-production"}]
        out.append(d)
print(yaml.safe_dump_all(out))
EOF
token_kubeconfig() { python3 - "$ADMIN_KUBECONFIG" "$(ka -n "$NS" create token "$1" --duration=6h)" <<'EOF'
import sys, yaml
k = yaml.safe_load(open(sys.argv[1])); k["users"][0]["user"] = {"token": sys.argv[2]}
print(yaml.safe_dump(k))
EOF
}
token_kubeconfig ems-deployer >"$DEPLOYER_KUBECONFIG"; token_kubeconfig ems-release-reader >"$READER_KUBECONFIG"
chmod 600 "$DEPLOYER_KUBECONFIG" "$READER_KUBECONFIG"
secret() { ka -n "$NS" create secret generic "$@" --dry-run=client -o yaml | ka apply -f - >/dev/null; }
for svc in identity employee org leave timesheet claim recruitment engagement document notification; do
  secret "$svc-service-db" --from-literal=username="${svc}_app" --from-literal=password="$(dep app-password)"
  secret "$svc-service-db-migrator" --from-literal=username="${svc}_migrator" --from-literal=password="$(dep migrator-password)"
done
for svc in identity notification; do
  secret "$svc-rabbitmq" --from-literal=username=ems_production --from-literal=password="$(dep mq-password)"
done
secret ems-storage --from-literal=access-key=unused --from-literal=secret-key=unused
[[ -f "$WORK/jwt-private.pem" ]] || { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$WORK/jwt-private.pem" -pubout -out "$WORK/jwt-public.pem"; }
secret identity-jwt --from-file=jwt-private.pem="$WORK/jwt-private.pem" --from-file=jwt-public.pem="$WORK/jwt-public.pem"
(cd "$SRC/deploy/secrets" && python3 -c 'import json,sys; import seal; print(json.dumps({"keys": [seal.public_jwk(open(sys.argv[1],"rb").read())]}))' "$WORK/jwt-public.pem") >"$WORK/jwks.json"
ka -n "$NS" create configmap identity-jwks --from-file=jwks.json="$WORK/jwks.json" --dry-run=client -o yaml | ka apply -f - >/dev/null
openssl x509 -checkend 3600 -noout -in "$WORK/prod-tls.crt" >/dev/null 2>&1 || openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=$HOST" -addext "subjectAltName=DNS:$HOST" \
  -keyout "$WORK/prod-tls.key" -out "$WORK/prod-tls.crt" 2>/dev/null
ka -n "$NS" create secret tls ems-tls --cert="$WORK/prod-tls.crt" --key="$WORK/prod-tls.key" --dry-run=client -o yaml | ka apply -f - >/dev/null
pass "administrator bootstrap: guardrails, production deployer and release reader (deploy/release/rbac), catalogued Secrets"

# ==============================================================================================
step "P1. The release reader (pre-approval plan identity) can read and change nothing"
can() { KUBECONFIG="$1" kubectl auth can-i "${@:2}" 2>/dev/null || true; }
rd="$(can "$READER_KUBECONFIG" get configmaps -n $NS)$(can "$READER_KUBECONFIG" list deployments -n $NS)$(can "$READER_KUBECONFIG" get secrets -n $NS)"
rd+="$(can "$READER_KUBECONFIG" patch deployments -n $NS)$(can "$READER_KUBECONFIG" create jobs -n $NS)$(can "$READER_KUBECONFIG" create configmaps -n $NS)$(can "$READER_KUBECONFIG" get secrets -n ems-production-postgres)"
[[ "$rd" == "yesyesnonononono" ]] && pass "reader: reads the record and Deployments; no Secret, no change, no Job, no lock" \
  || fail "reader permissions: $rd (expected yes yes no no no no no)"
dp="$(can "$DEPLOYER_KUBECONFIG" create deployments -n $NS)$(can "$DEPLOYER_KUBECONFIG" create jobs -n $NS)$(can "$DEPLOYER_KUBECONFIG" create namespaces)$(can "$DEPLOYER_KUBECONFIG" create deployments -n ems-development)$(can "$DEPLOYER_KUBECONFIG" create rolebindings -n $NS)"
[[ "$dp" == "yesyesnonono" ]] && pass "deployer: deploys and migrates in $NS only" || fail "deployer permissions: $dp"

export ENVIRONMENT=production OVERLAY="$SRC/deploy/release/verify/app-production" SECRETS_DIR="$SRC/deploy/secrets/production"
export SMOKE_BASE_URL="https://$HOST:$PORT" SMOKE_RESOLVE="$HOST:$PORT:127.0.0.1" SMOKE_CACERT="$WORK/prod-tls.crt"
export ROLLOUT_TIMEOUT=300s MIGRATE_PARALLELISM=1 SMOKE_OPS=true SMOKE_TIMEOUT=300
export PREFLIGHT='for s in identity-jwt identity-service-db notification-service-db identity-rabbitmq notification-rabbitmq ems-tls identity-service-db-migrator; do kubectl -n ems-production get secret "$s" >/dev/null 2>&1 || { echo "MISSING  Secret ems-production/$s"; exit 1; }; echo "OK       Secret ems-production/$s"; done'
cat >"$WORK/approvals.json" <<'EOF'
[{"user": {"login": "release-approver"}, "state": "approved", "comment": "production rehearsal", "environments": [{"name": "production"}]}]
EOF
dep_sh() { (cd "$SRC" && KUBECONFIG="$DEPLOYER_KUBECONFIG" RELEASE_RUN_URL="local:production.sh" deploy/release/deploy.sh "$@"); }
approved() { APPROVAL_FILE="$WORK/approvals.json" PROMOTION_FILE="$WORK/production-record.json" dep_sh "$@"; }
production_record() { # MANIFEST ACTION
  python3 - "$1" "$2" >"$WORK/production-record.json" <<'EOF'
import json, sys
m = json.load(open(sys.argv[1]))
print(json.dumps({"environment": "production", "release": m["release"], "backend": m["backend"], "frontend": m["frontend"],
                  "action": sys.argv[2], "tag": f"release-{m['release']}" if sys.argv[2] == "deploy" else None,
                  "run": "local:production.sh", "actor": "release-manager",
                  "approvals": [{"by": "release-approver", "state": "approved", "comment": "production rehearsal"}]}))
EOF
}
live_image() { ka -n "$NS" get deploy "$1" -o jsonpath='{.spec.template.spec.containers[0].image}'; }
record() { ka -n "$NS" get configmap ems-release -o "jsonpath={.data.${1//./\\.}}" 2>/dev/null | python3 -c 'import json,sys; t=sys.stdin.read(); print(json.loads(t)["release"] if t else "none")'; }
record_raw() { ka -n "$NS" get configmap ems-release -o "jsonpath={.data.${1//./\\.}}" 2>/dev/null; }
exact() { # NAME: every Deployment runs exactly that manifest's digest
  KUBECONFIG="$ADMIN_KUBECONFIG" python3 - "$WORK/$1.manifest.json" <<'EOF'
import json, subprocess, sys
m = json.load(open(sys.argv[1]))
live = {d["metadata"]["name"]: d["spec"]["template"]["spec"]["containers"][0]["image"]
        for d in json.loads(subprocess.run(["kubectl", "-n", "ems-production", "get", "deploy", "-o", "json"], capture_output=True, text=True, check=True).stdout)["items"]}
bad = [n for n, e in m["images"].items() if live.get(n) != e["image"]]
print("ok" if not bad else "MISMATCH " + " ".join(bad))
EOF
}
https() { local p=$1; shift; curl -s --max-time 10 --cacert "$WORK/prod-tls.crt" --resolve "$HOST:$PORT:127.0.0.1" "https://$HOST:$PORT$p" "$@"; }

plan_out=$(cd "$SRC" && KUBECONFIG="$READER_KUBECONFIG" PREFLIGHT="python3 deploy/release/release.py sealed-preflight production" \
  PLAN_OUT="$WORK/plan-p1.md" deploy/release/deploy.sh --plan "$WORK/p1.manifest.json" 2>&1) && rc=0 || rc=$?
echo "$plan_out" | sed 's/^/    /' | head -60
if [[ $rc == 0 ]] && grep -q "| identity-service |" <<<"$plan_out" && grep -q "V1..V8" <<<"$plan_out" && grep -q "WARNING" <<<"$plan_out" \
   && [[ -z "$(ka -n $NS get configmap ems-deploy-lock -o name 2>/dev/null)" && -z "$(ka -n $NS get deploy -o name)" ]]; then
  pass "plan as the reader: digests, migrations V1..V8 per service, schema check, sealed-secret preflight (fails here: no controller; shown as a warning before approval); no lock, nothing applied"
else fail "reader plan (rc $rc)"; fi

# ==============================================================================================
step "P2. Approval gate; release 1 to the empty production namespace"
if out=$(dep_sh "$WORK/p1.manifest.json" 2>&1); then fail "deployed production without an approval"
else
  grep -q "production changes only with a recorded approval" <<<"$out" && [[ -z "$(ka -n $NS get deploy -o name)" && -z "$(ka -n $NS get configmap ems-release -o name 2>/dev/null)" ]] \
    && pass "no approval: deploy.sh refuses production before the lock; no Deployment, no record" || { fail "unapproved refusal"; echo "$out" | tail -5; }
fi
echo '[{"user": {"login": "someone"}, "state": "approved", "environments": [{"name": "staging"}]}]' >"$WORK/wrong-approval.json"
if out=$(APPROVAL_FILE="$WORK/wrong-approval.json" dep_sh "$WORK/p1.manifest.json" 2>&1); then fail "a staging approval deployed production"
else grep -q "no approval for environment 'production'" <<<"$out" && pass "an approval of another environment does not count" || fail "wrong approval"; fi

production_record "$WORK/p1.manifest.json" deploy
if SMOKE_BOOTSTRAP=true approved "$WORK/p1.manifest.json" >"$WORK/prod-p1.txt" 2>&1; then
  pass "approved release 1 deployed: $(grep -c '^migrate: started' "$WORK/prod-p1.txt") migration Jobs, three waves Ready, anonymous smoke"
else fail "deploy p1"; tail -40 "$WORK/prod-p1.txt"; exit 1; fi
[[ "$(exact p1)" == ok ]] && pass "all 12 Deployments run exactly release 1's digests" || fail "p1 digests: $(exact p1)"
[[ "$(ka -n $NS get deploy identity-service -o jsonpath='{.status.readyReplicas}')" == 2 && "$(ka -n $NS get deploy ems-frontend -o jsonpath='{.status.readyReplicas}')" == 2 ]] \
  && pass "identity-service and ems-frontend run 2 Ready replicas each" || fail "replicas"

EMS_SMOKE_EMAIL="smoke-$(date +%s)@ems-verify.test"; EMS_SMOKE_PASSWORD="Smoke-$(rand)!9"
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
[[ "$code" == 201 && "$vcode" =~ ^20 ]] && pass "smoke account registered and verified through the production frontend" || fail "smoke account: register=$code verify=$vcode"
export EMS_SMOKE_EMAIL EMS_SMOKE_PASSWORD
if approved "$WORK/p1.manifest.json" >"$WORK/prod-p1b.txt" 2>&1 && grep -q "smoke: .* 0 failed" "$WORK/prod-p1b.txt"; then
  pass "release 1 with the full operational smoke: $(grep -c '^PASS' "$WORK/prod-p1b.txt") checks"
else fail "p1 full smoke"; tail -30 "$WORK/prod-p1b.txt"; fi
for c in "login through the BFF sets Secure HttpOnly SameSite=Lax" "refresh rotates the refresh cookie" "signed in, /dashboard renders" \
         "signed in, /profile renders" "anonymous, /dashboard redirects to sign-in" "static assets served" "static assets are cached as immutable"; do
  grep -q "PASS  .*$c" "$WORK/prod-p1b.txt" && pass "smoke: $c" || fail "smoke check missing: $c"
done
prod=$(record_raw promotion.json | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["approvals"][0]["by"], d["tag"])')
[[ "$(record current.json)" == "$R1" && "$prod" == "release-approver release-$R1" ]] && pass "record: current $R1, approved by release-approver, tag release-$R1" || fail "p1 record: $prod"

# Background probes: what users would see during a rollout.
login_probe() { # signed in as the smoke account, once a second /api/auth/me (BFF -> gateway -> identity): 200 = served
  # Not a failing login: the BFF rejects and rate-limits those (400 / 429) before identity sees them.
  local jar="$WORK/probe-$1.cookies"
  python3 -c 'import json,os; print(json.dumps({"email": os.environ["EMS_SMOKE_EMAIL"], "password": os.environ["EMS_SMOKE_PASSWORD"]}))' \
    | https /api/auth/login -o /dev/null -c "$jar" -X POST -H 'Content-Type: application/json' --data-binary @- || true
  while [[ ! -f "$WORK/probe.stop" ]]; do
    echo "$(https /api/auth/me -o /dev/null -b "$jar" -c "$jar" -w '%{http_code}')"
    sleep 1
  done >"$WORK/login-$1.txt"
  rm -f "$jar"
}
asset_probe() { # each round: a fresh /auth page and every script it references
  while [[ ! -f "$WORK/probe.stop" ]]; do
    local html assets n=0 bad=0 a c
    html=$(https /auth) || true
    assets=$(grep -o '/_next/static/[^"'"'"' ]*\.js' <<<"$html" | sort -u | head -25 || true)
    for a in $assets; do n=$((n + 1)); c=$(https "$a" -o /dev/null -w '%{http_code}'); [[ "$c" == 200 ]] || bad=$((bad + 1)); done
    echo "$(grep -o 'dpl=[A-Za-z0-9_-]*\|"buildId":"[^"]*"' <<<"$html" | head -1) $n $bad"
  done >"$WORK/assets-$1.txt"
}
start_probes() { rm -f "$WORK/probe.stop"; login_probe "$1" & PROBES+=($!); asset_probe "$1" & PROBES+=($!); }
stop_probes() { touch "$WORK/probe.stop"; sleep 3; for p in "${PROBES[@]}"; do kill "$p" 2>/dev/null || true; done; PROBES=(); }
probe_report() { # NAME -> "signed-in requests: N, not 200: K; asset rounds: R, rounds with a failed script: S (F scripts)"
  python3 - "$WORK/login-$1.txt" "$WORK/assets-$1.txt" <<'EOF'
import sys
codes = [l.strip() for l in open(sys.argv[1]) if l.strip()]
rounds = [l.split() for l in open(sys.argv[2]) if l.strip()]
rounds = [r for r in rounds if len(r) >= 2]
bad = [r for r in rounds if int(r[-1]) > 0]
print(f"signed-in requests {len(codes)}, not 200: {sum(c != '200' for c in codes)} ({', '.join(sorted(set(c for c in codes if c != '200'))) or '-'}); "
      f"asset rounds {len(rounds)}, rounds with a failed script {len(bad)} ({sum(int(r[-1]) for r in bad)} scripts)")
EOF
}

# ==============================================================================================
step "P3. Release 2 with a bad readiness probe: halt, exact restore, no success recorded"
production_record "$WORK/p2.manifest.json" deploy
start_probes badprobe
if out=$(OVERLAY="$SRC/deploy/release/verify/app-production-badprobe" ROLLOUT_TIMEOUT=120s approved "$WORK/p2.manifest.json" 2>&1); then
  stop_probes; fail "release 2 with a broken readiness probe reported success"
else
  stop_probes
  echo "$out" >"$WORK/prod-badprobe.txt"
  grep -q "DEPLOY FAILED at stage 'rollout'" <<<"$out" && grep -q "wave 1 did not become Ready" <<<"$out" \
    && pass "wave 1 (identity-service) never Ready: the deploy fails at rollout within the bounded timeout" || { fail "bad probe failure"; echo "$out" | tail -30; }
  ! grep -q "^deployed $R2" <<<"$out" && [[ "$(record current.json)" == "$R1" ]] && pass "no success reported or recorded: current is still $R1" || fail "bad probe recorded success"
  lf=$(record_raw last-failure.json | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["release"], d["stage"], d["outcome"])')
  [[ "$lf" == "$R2 rollout restored $R1" ]] && pass "last-failure: $lf" || fail "last-failure: $lf"
  probe=$(ka -n "$NS" get deploy identity-service -o jsonpath='{.spec.template.spec.containers[0].readinessProbe.httpGet.path}')
  [[ "$(live_image identity-service)" == "$(m p1 "m['images']['identity-service']['image']")" && "$probe" == /actuator/health/readiness ]] \
    && grep -q "undo identity-service to revision" <<<"$out" \
    && pass "identity-service restored to its previous revision: release 1's digest and its own readiness probe (not release 2's configuration)" || fail "restore: probe $probe"
  [[ "$(exact p1)" == ok ]] && pass "every Deployment runs release 1's digests again; the frontend (wave 3) was never touched" || fail "after restore: $(exact p1)"
  [[ "$(record_raw schema.json | python3 -c 'import json,sys; print(json.load(sys.stdin)["identity-service"]["flyway"])')" == 9 ]] \
    && pass "schema record: identity at V9 (the migration ran; release 1 is compatible: expand only)" || fail "schema after halt"
  [[ -z "$(ka -n $NS get configmap ems-deploy-lock -o name 2>/dev/null)" ]] && pass "lock released" || fail "lock left"
  r=$(probe_report badprobe); [[ "$r" == *"not 200: 0 "* && "$r" != "signed-in requests 0,"* ]] && pass "while it halted, every signed-in request was served by identity ($r)" || fail "availability during the halt: $r"
fi
approved "$WORK/p1.manifest.json" >"$WORK/prod-p1c.txt" 2>&1 && grep -q "smoke: .* 0 failed" "$WORK/prod-p1c.txt" \
  && pass "release 1 passes the full smoke after the restore" || { fail "smoke after restore"; tail -20 "$WORK/prod-p1c.txt"; }

# ==============================================================================================
step "P4. Release 2: rolling update, static assets measured during the rollout"
production_record "$WORK/p2.manifest.json" deploy
start_probes p2
if approved "$WORK/p2.manifest.json" >"$WORK/prod-p2.txt" 2>&1; then
  stop_probes
  pass "release 2 deployed: identity V9 already applied ($(grep -c '^migrate: started' "$WORK/prod-p2.txt") Job), rolling waves, full smoke"
  [[ "$(exact p2)" == ok ]] && pass "all 12 Deployments run exactly release 2's digests (staging-tested manifest, byte for byte)" || fail "p2 digests: $(exact p2)"
  [[ "$(record current.json)" == "$R2" && "$(record previous.json)" == "$R1" ]] && pass "record: current $R2, previous $R1" || fail "p2 record"
  r=$(probe_report p2)
  [[ "$r" == *"rounds with a failed script 0 "* && "$r" == *"not 200: 0 "* ]] \
    && pass "while the frontend rolled, every page found its scripts (ems-frontend-assets) and every signed-in request was served ($r)" \
    || fail "during the rollout: $r"
  probe_assets() { # NAME: the asset service holds the static files of both releases
    ka -n "$NS" exec deploy/ems-frontend-assets -c server -- sh -c 'ls /assets/_next/static' 2>/dev/null | tr '\n' ' '; }
  info "asset service holds: $(probe_assets)"
else stop_probes; fail "deploy p2"; tail -40 "$WORK/prod-p2.txt"; fi

# ==============================================================================================
step "P5. Operator rollback to release 1, browser check, then release 2 again"
production_record "$WORK/p1.manifest.json" rollback
plan_rb=$(cd "$SRC" && KUBECONFIG="$READER_KUBECONFIG" PREFLIGHT=true deploy/release/deploy.sh --plan "$WORK/p1.manifest.json" 2>&1) || true
grep -q "compatible" <<<"$plan_rb" && pass "rollback plan (reader): release 1 is compatible with the V9 schema" || fail "rollback plan"
start_probes rollback
if approved --rollback >"$WORK/prod-rollback.txt" 2>&1; then
  stop_probes
  grep -q "migrations (skipped" "$WORK/prod-rollback.txt" && grep -q "smoke: .* 0 failed" "$WORK/prod-rollback.txt" \
    && pass "deploy.sh --rollback: release 1 again, no migrations, full smoke (cookies, refresh, navigation, static assets)" || fail "rollback content"
  [[ "$(exact p1)" == ok && "$(record current.json)" == "$R1" && "$(record previous.json)" == none ]] && pass "record: current $R1, no previous (history keeps $R2)" || fail "rollback record"
  [[ "$(record_raw history.json | python3 -c 'import json,sys; print(" ".join(e["release"] for e in json.load(sys.stdin)))')" == "$R1 $R2" ]] \
    && pass "history: $R1 $R2 (manifests kept for later rollbacks)" || fail "history"
  r=$(probe_report rollback)
  [[ "$r" == *"rounds with a failed script 0 "* && "$r" == *"not 200: 0 "* ]] \
    && pass "while rolling back, every page found its scripts and every signed-in request was served ($r)" \
    || fail "during the rollback: $r"
else stop_probes; fail "rollback"; tail -40 "$WORK/prod-rollback.txt"; fi

# A real browser after the rollback: sign in, the signed-in pages, a reload after the access
# cookie is gone (refresh), every script loads.
cat >"$WORK/browser.cjs" <<'EOF'
const { chromium } = require("@playwright/test");
(async () => {
  const [base, host, port, email, password] = process.argv.slice(2);
  const browser = await chromium.launch({ args: [`--host-resolver-rules=MAP ${host} 127.0.0.1`] });
  const context = await browser.newContext({ ignoreHTTPSErrors: true, baseURL: base });
  const page = await context.newPage();
  const failed = [];
  page.on("response", (r) => { if (r.url().includes("/_next/static/") && r.status() !== 200) failed.push(`${r.status()} ${r.url()}`); });
  page.on("pageerror", (e) => failed.push(`pageerror ${e.message}`));
  const out = {};
  await page.goto("/auth");
  const field = async (label, type) => (await page.getByLabel(label, { exact: true }).count()) ? page.getByLabel(label, { exact: true }) : page.locator(`input[type=${type}]`).first();
  await (await field("Email", "email")).fill(email);
  await (await field("Password", "password")).fill(password);
  await page.getByRole("button", { name: /sign in/i }).first().click();
  await page.waitForURL((u) => !u.pathname.startsWith("/auth"), { timeout: 30000 });
  out.afterLogin = new URL(page.url()).pathname;
  const cookies = await context.cookies();
  out.cookies = cookies.filter((c) => ["access_token", "refresh_token"].includes(c.name)).map((c) => `${c.name}:${c.secure ? "Secure" : "-"}:${c.httpOnly ? "HttpOnly" : "-"}:${c.sameSite}`).sort();
  for (const path of ["/dashboard", "/profile"]) {
    const r = await page.goto(path);
    out[path] = `${r.status()} ${new URL(page.url()).pathname}`;
  }
  await context.clearCookies({ name: "access_token" });
  const r = await page.goto("/dashboard");
  out.refresh = `${r.status()} ${new URL(page.url()).pathname}`;
  out.failed = failed;
  console.log(JSON.stringify(out));
  await browser.close();
})().catch((e) => { console.log(JSON.stringify({ error: String(e) })); process.exit(1); });
EOF
if b=$(cd "$FRONTEND_DIR" && NODE_PATH="$FRONTEND_DIR/node_modules" timeout 120 node "$WORK/browser.cjs" "https://$HOST:$PORT" "$HOST" "$PORT" "$EMS_SMOKE_EMAIL" "$EMS_SMOKE_PASSWORD" 2>&1); then
  echo "    $b"
  python3 - "$b" <<'EOF' && pass "browser (Chromium) on the rolled-back release: sign-in, /dashboard and /profile, reload with only the refresh cookie, every script 200, Secure HttpOnly cookies" || fail "browser check: $b"
import json, sys
o = json.loads(sys.argv[1].strip().splitlines()[-1])
ok = (not o["afterLogin"].startswith("/auth") and o["/dashboard"] == "200 /dashboard" and o["/profile"] == "200 /profile"
      and o["refresh"] == "200 /dashboard" and not o["failed"]
      and o["cookies"] == ["access_token:Secure:HttpOnly:Lax", "refresh_token:Secure:HttpOnly:Lax"])
sys.exit(0 if ok else 1)
EOF
else fail "browser check did not run: $b"; fi

production_record "$WORK/p2.manifest.json" deploy
approved "$WORK/p2.manifest.json" >"$WORK/prod-p2b.txt" 2>&1 && [[ "$(record current.json)" == "$R2" && "$(exact p2)" == ok ]] \
  && pass "release 2 deployed again after the rollback (roll forward)" || { fail "roll forward"; tail -20 "$WORK/prod-p2b.txt"; }

# ==============================================================================================
step "Leak check"
if grep -rqF "$EMS_SMOKE_PASSWORD" "$WORK"/prod-*.txt "$WORK/production.log" "$WORK"/plan-*.md 2>/dev/null; then fail "the smoke password appears in output"
else pass "the smoke account's password appears in no deploy output, plan or log"; fi

echo
echo "== $PASS passed, $FAIL failed   [$(date +%H:%M:%S)]"
[[ $FAIL -eq 0 ]]
