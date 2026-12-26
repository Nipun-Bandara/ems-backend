#!/usr/bin/env bash
# Disposable-cluster verification of deploy/k8s/base (deploy/k8s/README.md).
#
#     deploy/k8s/verify/verify.sh [--keep] [--skip-build]
#
# Needs docker, kind >= 0.24 and kubectl. Creates (and unless --keep, deletes) the kind cluster
# "ems-verify". Touches nothing outside that cluster and the local Docker image store.
#
# VERIFY_SERVICES       Spring services kept running for the functional checks
#                       (default: the four the checks exercise). Every image is still started
#                       once, in batches of BATCH_SIZE, to prove it boots against the test deps.
# FRONTEND_DIR          ems-frontend checkout (default: ../ems-frontend next to this repo).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
FRONTEND_DIR="${FRONTEND_DIR:-$REPO/../ems-frontend}"
CLUSTER=ems-verify
NS=ems-verify
WORK="$HERE/overlay/.work"
KEEP=false
SKIP_BUILD=false
BATCH_SIZE="${BATCH_SIZE:-3}"
VERSION=0.0.1-SNAPSHOT
FRONTEND_VERSION=0.1.0
CURL_IMAGE=curlimages/curl:8.11.1

ALL_SERVICES=(api-gateway identity-service employee-service org-service leave-service
  timesheet-service claim-service recruitment-service engagement-service document-service
  notification-service)
read -r -a KEEP_SERVICES <<<"${VERIFY_SERVICES:-api-gateway identity-service employee-service notification-service}"

for arg in "$@"; do
  case "$arg" in
    --keep) KEEP=true ;;
    --skip-build) SKIP_BUILD=true ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

PASS=0; FAIL=0
pass() { echo "PASS  $*"; PASS=$((PASS + 1)); }
fail() { echo "FAIL  $*"; FAIL=$((FAIL + 1)); }
step() { echo; echo "=== $*"; }
k() { kubectl --context "kind-$CLUSTER" "$@"; }

cleanup() {
  if [[ "$KEEP" == false ]]; then
    kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

# --- 1. Images -------------------------------------------------------------------------
if [[ "$SKIP_BUILD" == false ]]; then
  step "Build jars and images"
  (cd "$REPO" && mvn -B -q package -DskipTests)
  for s in "${ALL_SERVICES[@]}"; do
    docker build -q -t "ems/$s:$VERSION" "$REPO/$s" >/dev/null
    echo "built ems/$s:$VERSION"
  done
  docker build -q -t "ems/ems-frontend:$FRONTEND_VERSION" "$FRONTEND_DIR" >/dev/null
  echo "built ems/ems-frontend:$FRONTEND_VERSION"
fi

for s in "${ALL_SERVICES[@]}"; do
  user=$(docker image inspect -f '{{.Config.User}}' "ems/$s:$VERSION")
  [[ "$user" == "10001:10001" ]] && pass "ems/$s runs as $user" || fail "ems/$s user is '$user'"
done
user=$(docker image inspect -f '{{.Config.User}}' "ems/ems-frontend:$FRONTEND_VERSION")
[[ "$user" == "1000:1000" ]] && pass "ems/ems-frontend runs as $user" || fail "ems/ems-frontend user is '$user'"

# --- 2. Render ------------------------------------------------------------------------
step "Render"
k_render_base=$(kubectl kustomize "$REPO/deploy/k8s/base")
if grep -qE 'image: .*:latest$|image: [^:@]+$' <<<"$k_render_base"; then
  fail "base renders an image without an explicit tag"
else
  pass "base renders; every image has an explicit, non-latest tag"
fi

# --- 3. Cluster and test dependencies ---------------------------------------------------
step "Cluster"
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --wait 120s
for s in "${ALL_SERVICES[@]}"; do kind load docker-image --name "$CLUSTER" "ems/$s:$VERSION" >/dev/null; done
kind load docker-image --name "$CLUSTER" "ems/ems-frontend:$FRONTEND_VERSION" >/dev/null
# Test images the host already has are side-loaded rather than pulled again by the node.
for img in postgres:17 rabbitmq:4-management redis:7-alpine mailhog/mailhog:v1.0.1 "$CURL_IMAGE"; do
  docker image inspect "$img" >/dev/null 2>&1 && kind load docker-image --name "$CLUSTER" "$img" >/dev/null || true
done

mkdir -p "$WORK"
rand() { head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }
if [[ ! -f "$WORK/deps.env" ]]; then
  PG=$(rand); RMQ=$(rand); MINIO=$(rand)
  printf 'postgres-password=%s\nrabbitmq-password=%s\nminio-password=%s\n' "$PG" "$RMQ" "$MINIO" >"$WORK/deps.env"
  printf 'username=ems\npassword=%s\n' "$PG" >"$WORK/db.env"
  printf 'username=ems\npassword=%s\n' "$RMQ" >"$WORK/rabbitmq.env"
  printf 'access-key=ems_verify_minio\nsecret-key=%s\n' "$MINIO" >"$WORK/storage.env"
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$WORK/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$WORK/jwt-private.pem" -pubout -out "$WORK/jwt-public.pem"
fi

k apply -f - <<<"$(kubectl create namespace ems-deps --dry-run=client -o yaml)" >/dev/null
k -n ems-deps create secret generic ems-deps-credentials --from-env-file="$WORK/deps.env" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-deps create configmap postgres-init --from-file=init.sql="$REPO/db/init.sql" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
k apply -f "$HERE/deps.yaml" >/dev/null
k -n ems-deps wait --for=condition=Available deploy --all --timeout=900s

# --- 4. Apply the application ----------------------------------------------------------
step "Apply"
k apply -f "$HERE/overlay/namespace.yaml" >/dev/null
if k apply --dry-run=server -k "$HERE/overlay" >/dev/null; then
  pass "every rendered object passes server-side validation"
else
  fail "server-side dry run rejected the overlay"
fi
k apply -k "$HERE/overlay" >/dev/null
for s in "${ALL_SERVICES[@]}"; do k -n "$NS" scale "deploy/$s" --replicas=0 >/dev/null; done

wait_ready() { k -n "$NS" rollout status "deploy/$1" --timeout=300s >/dev/null; }

# Every image boots: in batches, so a laptop-sized node can hold them.
step "Every Spring image starts and becomes Ready"
batch=()
start_batch() {
  for s in "${batch[@]}"; do k -n "$NS" scale "deploy/$s" --replicas=1 >/dev/null; done
  for s in "${batch[@]}"; do
    if wait_ready "$s"; then pass "$s Ready"; else fail "$s not Ready"; k -n "$NS" logs "deploy/$s" --tail=40 || true; fi
  done
  for s in "${batch[@]}"; do
    [[ " ${KEEP_SERVICES[*]} " == *" $s "* ]] || k -n "$NS" scale "deploy/$s" --replicas=0 >/dev/null
  done
  batch=()
}
for s in "${ALL_SERVICES[@]}"; do
  [[ " ${KEEP_SERVICES[*]} " == *" $s "* ]] && continue
  batch+=("$s"); [[ ${#batch[@]} -ge $BATCH_SIZE ]] && start_batch
done
[[ ${#batch[@]} -gt 0 ]] && start_batch
batch=("${KEEP_SERVICES[@]}"); start_batch
if wait_ready ems-frontend; then pass "ems-frontend Ready"; else fail "ems-frontend not Ready"; fi

# --- 5. Probes ---------------------------------------------------------------------------
step "Probes"
pod=$(k -n "$NS" get pod -l app.kubernetes.io/name=employee-service -o jsonpath='{.items[0].metadata.name}')
probes=$(k -n "$NS" get pod "$pod" -o jsonpath='{.spec.containers[0].startupProbe.httpGet.path} {.spec.containers[0].livenessProbe.httpGet.path} {.spec.containers[0].readinessProbe.httpGet.path}')
[[ "$probes" == "/actuator/health/liveness /actuator/health/liveness /actuator/health/readiness" ]] \
  && pass "startup/liveness/readiness wired to the Boot probe groups ($probes)" || fail "probe paths: $probes"
if k -n "$NS" get events --field-selector "involvedObject.kind=Pod,reason=Unhealthy" -o jsonpath='{range .items[*]}{.message}{"\n"}{end}' \
  | grep -q "Startup probe failed"; then
  pass "startup probe held pods back while the JVM booted (Unhealthy: Startup probe failed events)"
else
  echo "note  no startup-probe failure recorded (every JVM answered on its first probe)"
fi
restarts=$(k -n "$NS" get pods -o jsonpath='{range .items[*]}{.status.containerStatuses[0].restartCount}{"\n"}{end}' | awk '{s+=$1} END {print s+0}')
[[ "$restarts" == 0 ]] && pass "no container restarts (liveness never fired during startup)" || fail "$restarts container restarts"

# A helper pod to run curl from. $1 name, $2 namespace, $3 extra labels.
runner() {
  k -n "$2" delete pod "$1" --ignore-not-found --wait=true >/dev/null 2>&1 || true
  k -n "$2" run "$1" --image="$CURL_IMAGE" --restart=Never --labels="${3:-app.kubernetes.io/name=$1}" \
    --overrides='{"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"'"$1"'","image":"'"$CURL_IMAGE"'","command":["sleep","3600"],"securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}}}]}}' >/dev/null
  k -n "$2" wait --for=condition=Ready "pod/$1" --timeout=120s >/dev/null
}
# HTTP status, or 000 when the connection could not be made.
status() { local p=$1 ns=$2; shift 2; k -n "$ns" exec "$p" -- curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$@" || true; }

# --- 6. Traffic through the entry points, messaging and storage --------------------------
step "Gateway traffic, messaging and storage"
runner untrusted "$NS"
GW=http://api-gateway:8080
FE=http://ems-frontend:3000

code=$(status untrusted "$NS" "$FE/healthz")
[[ "$code" == 200 ]] && pass "frontend /healthz answers 200 without calling the backend" || fail "frontend /healthz: $code"

email="verify-$(date +%s)@ems-verify.test"; password='Verify-Passw0rd!'
code=$(status untrusted "$NS" -X POST "$GW/api/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"username\":\"verify$(date +%s)\",\"password\":\"$password\"}")
[[ "$code" =~ ^20 ]] && pass "register through the gateway → identity-service ($code)" || fail "register: $code"

token=""
for _ in $(seq 1 30); do
  token=$(k -n ems-deps exec deploy/mailhog -- wget -qO- "http://127.0.0.1:8025/api/v2/search?kind=to&query=$email" 2>/dev/null \
    | python3 -c '
import json, re, sys, quopri, urllib.parse
for m in json.load(sys.stdin).get("items", []):
    body = m["Content"]["Body"]
    if "quoted-printable" in "".join(m["Content"]["Headers"].get("Content-Transfer-Encoding", [""])).lower():
        body = quopri.decodestring(body.encode()).decode()
    t = re.search(r"token=([A-Za-z0-9_.~%-]+)", body)
    if t:
        print(urllib.parse.unquote(t.group(1))); break
') || true
  [[ -n "$token" ]] && break; sleep 2
done
[[ -n "$token" ]] && pass "verification mail delivered: identity outbox → RabbitMQ → notification-service → SMTP" \
  || fail "no verification mail for $email"
code=$(status untrusted "$NS" "$GW/api/auth/verify?token=$token")
[[ "$code" =~ ^20 ]] && pass "email verified through the gateway ($code)" || fail "verify: $code"

# Login through the frontend's BFF. The cookies are Secure (NODE_ENV=production), so curl
# rightly refuses to store them over this plain-HTTP in-cluster hop: read Set-Cookie instead.
headers=$(k -n "$NS" exec untrusted -- curl -s -D - -o /dev/null -X POST "$FE/api/auth/login" \
  -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"$password\"}" | tr -d '\r') || true
login_code=$(head -1 <<<"$headers" | awk '{print $2}')
set_cookies=$(grep -i '^set-cookie:' <<<"$headers" || true)
secure=$(grep -ciE '(access|refresh)_token=[^;]+;.*secure' <<<"$set_cookies" || true)
httponly=$(grep -ciE '(access|refresh)_token=[^;]+;.*httponly' <<<"$set_cookies" || true)
cookie_hdr=$(sed -nE 's/^set-cookie: *((access|refresh)_token=[^;]+);.*/\1/Ip' <<<"$set_cookies" | paste -sd ';' -)
me_code=$(status untrusted "$NS" "$FE/api/auth/me" -H "Cookie: $cookie_hdr")
[[ "$login_code" == 200 && "$secure" == 2 && "$httponly" == 2 && "$me_code" == 200 ]] \
  && pass "login via frontend BFF → gateway sets both session cookies (Secure, HttpOnly); /api/auth/me with them → 200" \
  || fail "BFF login: login=$login_code secure=$secure httponly=$httponly me=$me_code"
access=$(k -n "$NS" exec untrusted -- curl -s -X POST "$GW/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"password\":\"$password\"}" | sed -E 's/.*"token":"([^"]+)".*/\1/')
user_id=$(k -n "$NS" exec untrusted -- curl -s "$GW/api/auth/me" -H "Authorization: Bearer $access" | sed -E 's/.*"userId":"?([^",]+)"?.*/\1/')

code=$(status untrusted "$NS" "$GW/api/employees/me" -H "Authorization: Bearer $access")
[[ "$code" =~ ^(200|404)$ ]] && pass "authenticated request routed gateway → employee-service ($code)" || fail "employees/me: $code"

if k -n ems-deps exec deploy/minio -- sh -c 'ls /data' 2>/dev/null | grep -q ems-avatars; then
  pass "employee-service created its bucket in object storage (MinIO)"
else
  fail "ems-avatars bucket missing in MinIO"
fi

# --- 7. Isolation: no direct access, no header spoofing ----------------------------------
step "Network isolation"
code=$(status untrusted "$NS" "http://employee-service:8083/api/employees/me" -H "X-User-Id: $user_id" -H 'X-User-Roles: SYSTEM_ADMIN')
[[ "$code" == 000 ]] && pass "untrusted pod cannot connect to employee-service:8083, forged identity headers or not" \
  || fail "untrusted pod reached employee-service directly ($code)"
code=$(status untrusted "$NS" "http://identity-service:8081/api/users" -H "X-User-Id: $user_id" -H 'X-User-Roles: SYSTEM_ADMIN')
[[ "$code" == 000 ]] && pass "untrusted pod cannot connect to identity-service:8081" || fail "identity-service reachable ($code)"
code=$(status untrusted "$NS" "http://employee-service:18083/actuator/health")
[[ "$code" == 000 ]] && pass "untrusted pod cannot reach a management port" || fail "management port reachable ($code)"
code=$(status untrusted "$NS" "http://api-gateway:18080/actuator/prometheus")
[[ "$code" == 000 ]] && pass "untrusted pod cannot reach the gateway's management port" || fail "gateway management reachable ($code)"

# The frontend is an entry point, but it is still not allowed to bypass the gateway.
fe_pod=$(k -n "$NS" get pod -l app.kubernetes.io/name=ems-frontend -o jsonpath='{.items[0].metadata.name}')
code=$(k -n "$NS" exec "$fe_pod" -- node -e "fetch('http://employee-service:8083/api/employees/me',{headers:{'X-User-Id':'$user_id'},signal:AbortSignal.timeout(5000)}).then(r=>console.log(r.status)).catch(()=>console.log('000'))")
[[ "$code" == 000 ]] && pass "frontend pod cannot bypass the gateway to a domain service" || fail "frontend reached employee-service ($code)"

# Forged headers through the gateway: replaced or stripped, so no identity without a token.
code=$(status untrusted "$NS" "$GW/api/employees/me" -H "X-User-Id: $user_id" -H 'X-User-Roles: SYSTEM_ADMIN')
[[ "$code" == 401 ]] && pass "forged X-User-Id through the gateway without a token → 401" || fail "forged headers via gateway: $code"

# Positive control: a pod in a namespace labelled for monitoring reaches management ports only.
k create namespace ems-verify-monitoring --dry-run=client -o yaml | k apply -f - >/dev/null
k label namespace ems-verify-monitoring ems.io/monitoring=true --overwrite >/dev/null
runner scraper ems-verify-monitoring
code=$(status scraper ems-verify-monitoring "http://employee-service.$NS:18083/actuator/prometheus")
[[ "$code" == 200 ]] && pass "monitoring namespace scrapes employee-service:18083 (policy enforced selectively, not a dead network)" \
  || fail "monitoring scrape: $code"
code=$(status scraper ems-verify-monitoring "http://employee-service.$NS:8083/api/employees/me" -H "X-User-Id: $user_id")
[[ "$code" == 000 ]] && pass "monitoring namespace still cannot reach the application port" || fail "monitoring reached app port ($code)"

# --- 8. Graceful shutdown under load -----------------------------------------------------
step "Rolling restart under load"
# The gateway rate-limits per client (left-most X-Forwarded-For, 50/min). A distinct forwarded
# address per request stands in for many users behind the ingress, so this measures dropped
# requests during the rollout rather than throttling.
k -n "$NS" exec untrusted -- sh -c "rm -f /tmp/codes; i=0; end=\$((\$(date +%s)+${DRAIN_SECONDS:-75})); \
  while [ \$(date +%s) -lt \$end ]; do i=\$((i+1)); curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 \
  -H \"X-Forwarded-For: 10.99.\$((i/250%250)).\$((i%250))\" \
  -H 'Authorization: Bearer $access' $GW/api/employees/me >>/tmp/codes; done" &
load=$!
old=$(k -n "$NS" get pod -l app.kubernetes.io/name=employee-service -o jsonpath='{.items[0].metadata.name}')
k -n "$NS" logs -f "$old" >"$WORK/old-employee.log" 2>&1 &
sleep 3
k -n "$NS" rollout restart deploy/employee-service >/dev/null
k -n "$NS" rollout status deploy/employee-service --timeout=300s >/dev/null
wait "$load" || true
total=$(k -n "$NS" exec untrusted -- sh -c 'wc -l </tmp/codes')
bad=$(k -n "$NS" exec untrusted -- sh -c "grep -cvE '^(200|404)$' /tmp/codes || true")
k -n "$NS" exec untrusted -- sh -c 'sort /tmp/codes | uniq -c'
[[ "$bad" == 0 && "$total" -gt 50 ]] && pass "rolling restart of employee-service: $total requests through the gateway, 0 failed" \
  || fail "rolling restart: $bad of $total requests failed"
term=$(k -n "$NS" get events --field-selector reason=Killing -o jsonpath='{range .items[*]}{.involvedObject.name}{"\n"}{end}' | grep -c employee-service || true)
[[ "$term" -ge 1 ]] && pass "old employee-service pod terminated through preStop + SIGTERM" || fail "no Killing event for employee-service"
if grep -q "Commencing graceful shutdown" "$WORK/old-employee.log" && grep -q "Graceful shutdown complete" "$WORK/old-employee.log"; then
  pass "old pod logged Spring's graceful shutdown start and completion"
else
  fail "no graceful shutdown in the old pod's log"; tail -20 "$WORK/old-employee.log"
fi

# The frontend: page renders through the Node server during its own rolling restart.
k -n "$NS" exec untrusted -- sh -c "rm -f /tmp/fe; end=\$((\$(date +%s)+${DRAIN_SECONDS:-60})); \
  while [ \$(date +%s) -lt \$end ]; do curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 $FE/auth >>/tmp/fe; done" &
load=$!
sleep 3
k -n "$NS" rollout restart deploy/ems-frontend >/dev/null
k -n "$NS" rollout status deploy/ems-frontend --timeout=300s >/dev/null
wait "$load" || true
total=$(k -n "$NS" exec untrusted -- sh -c 'wc -l </tmp/fe')
bad=$(k -n "$NS" exec untrusted -- sh -c "grep -cv '^200$' /tmp/fe || true")
[[ "$bad" == 0 && "$total" -gt 50 ]] && pass "rolling restart of ems-frontend: $total page requests, 0 failed" \
  || fail "frontend rolling restart: $bad of $total requests failed"

echo
echo "passed: $PASS  failed: $FAIL"
[[ "$FAIL" == 0 ]]
