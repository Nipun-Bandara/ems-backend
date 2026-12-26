#!/usr/bin/env bash
# Disposable-cluster verification of the environment overlays (docs/deployment.md).
#
#     deploy/k8s/overlays/verify/verify.sh [--keep]
#
# Needs docker, kind >= 0.24, kubectl, openssl, python3 + PyYAML, and the ems/* images built by
# deploy/k8s/verify/verify.sh (item 52). Creates (and unless --keep, deletes) the kind cluster
# "ems-overlays"; downloads the pinned Gateway API v1.7.0 CRDs and checks their sha256.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OVERLAYS="$(cd "$HERE/.." && pwd)"
CLUSTER=ems-overlays
WORK="$HERE/.work"
KEEP=false
[[ "${1:-}" == "--keep" ]] && KEEP=true
CURL_IMAGE=curlimages/curl:8.11.1
GATEWAY_API_URL=https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.7.0/standard-install.yaml
GATEWAY_API_SHA256=4e2602c4cbe1afbc394d86f4ac6522e1a5263b01133bba1e40a6d1a549e753a1
ENVS=(development staging)
HTTPS_PORT=18443
HTTP_PORT=18080

PASS=0; FAIL=0
pass() { echo "PASS  $*"; PASS=$((PASS + 1)); }
fail() { echo "FAIL  $*"; FAIL=$((FAIL + 1)); }
step() { echo; echo "=== $*"; }
k() { kubectl --context "kind-$CLUSTER" "$@"; }
cleanup() { [[ "$KEEP" == true ]] || kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true; }
trap cleanup EXIT
rand() { head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24; }

# --- 1. Render and validate ---------------------------------------------------------------
step "Render and validate the committed overlays"
if "$OVERLAYS/validate.py"; then pass "development, staging and production render and pass structural validation"
else fail "structural validation"; fi

if "$OVERLAYS/validate.py" --deployable "$OVERLAYS/production" >"$WORK.prod-gate.txt" 2>&1; then
  fail "production with placeholder hosts was accepted as deployable"
else
  pass "production as committed is refused as deployable ($(grep -c '^      - ' "$WORK.prod-gate.txt") findings: placeholders, CIDRs, undigested images)"
fi
rm -f "$WORK.prod-gate.txt"

# Fixtures: a completed production overlay must pass the gate; tampered ones must not.
mkdir -p "$WORK/fixtures"
fx="$WORK/fixtures/production-complete"; mkdir -p "$fx"
cp "$OVERLAYS/production/replacements.yaml" "$fx/"
cat >"$fx/endpoints.env" <<'EOF'
PUBLIC_HOST=ems.fixture.test
POSTGRES_HOST=pg.prod.fixture.test
RABBITMQ_HOST=mq.prod.fixture.test
REDIS_HOST=redis.prod.fixture.test
STORAGE_ENDPOINT=https://s3.prod.fixture.test
STORAGE_PUBLIC_ENDPOINT=https://files.fixture.test
MAIL_HOST=smtp.fixture.test
MAIL_FROM=no-reply@ems.fixture.test
EOF
{
  echo "apiVersion: kustomize.config.k8s.io/v1beta1"
  echo "kind: Kustomization"
  echo "resources: [../../../../production]"
  echo "configMapGenerator: [{name: ems-endpoints, behavior: merge, envs: [endpoints.env]}]"
  echo "replacements: [{path: replacements.yaml}]"
  echo "patches:"
  i=0
  for p in egress-postgres egress-rabbitmq egress-redis egress-storage egress-smtp; do
    echo "  - target: {kind: NetworkPolicy, name: $p}"
    echo "    patch: '[{\"op\":\"replace\",\"path\":\"/spec/egress/0/to\",\"value\":[{\"ipBlock\":{\"cidr\":\"10.20.0.$((10 + i))/32\"}}]}]'"
    i=$((i + 1))
  done
  echo "images:"
  for s in api-gateway identity-service employee-service org-service leave-service timesheet-service claim-service \
    recruitment-service engagement-service document-service notification-service ems-frontend; do
    echo "  - {name: registry.example.invalid/ems/$s, newName: registry.fixture.test/ems/$s, digest: sha256:$(printf '%s' "$s" | sha256sum | cut -d' ' -f1)}"
  done
} >"$fx/kustomization.yaml"
"$OVERLAYS/validate.py" --deployable "$fx" >/dev/null \
  && pass "a production overlay with real endpoints, CIDRs and digests passes the deployable gate" \
  || { fail "completed production fixture rejected"; "$OVERLAYS/validate.py" --deployable "$fx" || true; }

tamper() { # $1 name, $2 extra kustomization lines, $3 expected finding
  local t="$WORK/fixtures/$1"; mkdir -p "$t"
  printf 'apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources: [../../../../staging]\n%s\n' "$2" >"$t/kustomization.yaml"
  if out=$("$OVERLAYS/validate.py" "$t" 2>&1); then fail "tampered overlay ($1) passed validation"
  elif grep -q "$3" <<<"$out"; then pass "validation rejects $1"
  else fail "tampered overlay ($1) failed for another reason: $out"; fi
}
tamper plaintext-secret "secretGenerator: [{name: leaked, literals: [password=hunter2]}]" "is rendered from the repository"
tamper literal-password "patches: [{target: {kind: Deployment, name: identity-service}, patch: '[{\"op\":\"add\",\"path\":\"/spec/template/spec/containers/0/env/-\",\"value\":{\"name\":\"DB_PASSWORD\",\"value\":\"x\"}}]'}]" "as a literal"
tamper public-gateway-route "patches: [{target: {kind: HTTPRoute, name: ems-frontend}, patch: '[{\"op\":\"replace\",\"path\":\"/spec/rules/0/backendRefs/0/name\",\"value\":\"api-gateway\"}]'}]" "publishes api-gateway"
tamper open-gateway "patches: [{target: {kind: NetworkPolicy, name: api-gateway-ingress}, patch: '[{\"op\":\"remove\",\"path\":\"/spec/ingress/0/from\"}]'}]" "accepts ingress from any source"

# --- 2. Cluster, ingress controller, dependencies -----------------------------------------
step "Cluster"
for img in ems/api-gateway:0.0.1-SNAPSHOT ems/identity-service:0.0.1-SNAPSHOT ems/notification-service:0.0.1-SNAPSHOT ems/ems-frontend:0.1.0; do
  docker image inspect "$img" >/dev/null 2>&1 || { echo "missing $img: build it with deploy/k8s/verify/verify.sh first" >&2; exit 2; }
done
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --wait 120s
for img in ems/api-gateway:0.0.1-SNAPSHOT ems/identity-service:0.0.1-SNAPSHOT ems/notification-service:0.0.1-SNAPSHOT \
  ems/ems-frontend:0.1.0 traefik:v3.8.3 postgres:17 rabbitmq:4-management redis:7-alpine mailhog/mailhog:v1.0.1 "$CURL_IMAGE"; do
  docker image inspect "$img" >/dev/null 2>&1 && kind load docker-image --name "$CLUSTER" "$img" >/dev/null
done

crds="$WORK/gateway-api-standard-install.yaml"
[[ -f "$crds" ]] || curl -fsSL -o "$crds" "$GATEWAY_API_URL"
echo "$GATEWAY_API_SHA256  $crds" | sha256sum -c --quiet
k apply --server-side -f "$crds" >/dev/null
k wait --for=condition=Established crd/gateways.gateway.networking.k8s.io crd/httproutes.gateway.networking.k8s.io --timeout=60s >/dev/null

# Server-side validation of every committed overlay, including Gateway API objects.
for env in development staging production; do
  python3 - "$OVERLAYS/$env" <<'EOF' | k apply -f - >/dev/null
import subprocess, sys, yaml
out = subprocess.run(["kubectl", "kustomize", sys.argv[1]], capture_output=True, text=True, check=True).stdout
print(yaml.safe_dump(next(d for d in yaml.safe_load_all(out) if d and d["kind"] == "Namespace")))
EOF
  if kubectl kustomize "$OVERLAYS/$env" | k apply --dry-run=server -f - >/dev/null; then
    pass "$env overlay passes server-side validation (incl. Gateway/HTTPRoute schemas)"
  else
    fail "$env overlay rejected by the API server"
  fi
done
k delete namespace ems-production --wait=false >/dev/null

k apply -f "$HERE/traefik.yaml" >/dev/null
mkdir -p "$WORK"
if [[ ! -f "$WORK/deps.env" ]]; then
  {
    echo "admin-password=$(rand)"
    for env in "${ENVS[@]}"; do
      echo "$env-db-password=$(rand)"; echo "$env-mq-password=$(rand)"; echo "$env-storage-password=$(rand)"
    done
  } >"$WORK/deps.env"
fi
dep() { grep "^$1=" "$WORK/deps.env" | cut -d= -f2; }
k create namespace ems-test-deps --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-test-deps create secret generic test-deps --from-env-file="$WORK/deps.env" --dry-run=client -o yaml | k apply -f - >/dev/null
k apply -f "$HERE/deps.yaml" >/dev/null
k -n ems-test-deps wait --for=condition=Available deploy --all --timeout=900s >/dev/null
k -n traefik wait --for=condition=Available deploy/traefik --timeout=300s >/dev/null

step "Per-environment logins, databases and vhosts on the shared PostgreSQL and RabbitMQ"
DBS="identity_db employee_db org_db leave_db timesheet_db claim_db recruitment_db engagement_db document_db notification_db"
for env in "${ENVS[@]}"; do
  case $env in development) sfx=_dev ;; staging) sfx=_staging ;; esac
  role="ems_$env"
  sql="DO \$\$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='$role') THEN CREATE ROLE $role LOGIN; END IF; END\$\$;
ALTER ROLE $role PASSWORD '$(dep "$env-db-password")';"
  k -n ems-test-deps exec deploy/postgres -- psql -q -U admin -d admin -c "$sql" >/dev/null
  for db in $DBS; do
    k -n ems-test-deps exec deploy/postgres -- psql -q -U admin -d admin -tc "SELECT 1 FROM pg_database WHERE datname='$db$sfx'" | grep -q 1 \
      || k -n ems-test-deps exec deploy/postgres -- psql -q -U admin -d admin -c "CREATE DATABASE $db$sfx OWNER $role" >/dev/null
    k -n ems-test-deps exec deploy/postgres -- psql -q -U admin -d admin -c "REVOKE ALL ON DATABASE $db$sfx FROM PUBLIC" >/dev/null
  done
  k -n ems-test-deps exec deploy/rabbitmq -- sh -c "rabbitmqctl -q add_vhost ems-$env 2>/dev/null; \
    rabbitmqctl -q add_user $role '$(dep "$env-mq-password")' 2>/dev/null || rabbitmqctl -q change_password $role '$(dep "$env-mq-password")'; \
    rabbitmqctl -q set_permissions -p ems-$env $role '.*' '.*' '.*'" >/dev/null

  w="$HERE/$env/.work"; mkdir -p "$w"
  printf 'username=%s\npassword=%s\n' "$role" "$(dep "$env-db-password")" >"$w/db.env"
  printf 'username=%s\npassword=%s\n' "$role" "$(dep "$env-mq-password")" >"$w/rabbitmq.env"
  printf 'access-key=%s\nsecret-key=%s\n' "$role" "$(dep "$env-storage-password")" >"$w/storage.env"
  [[ -f "$w/jwt-private.pem" ]] || { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$w/jwt-private.pem" 2>/dev/null
    openssl pkey -in "$w/jwt-private.pem" -pubout -out "$w/jwt-public.pem"; }
done
# One test CA-less self-signed certificate covering both hosts.
if [[ ! -f "$WORK/tls.crt" ]]; then
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=verify.test" \
    -addext "subjectAltName=DNS:ems-development.verify.test,DNS:ems-staging.verify.test" \
    -keyout "$WORK/tls.key" -out "$WORK/tls.crt" 2>/dev/null
fi
for env in "${ENVS[@]}"; do cp "$WORK/tls.crt" "$WORK/tls.key" "$HERE/$env/.work/"; done
pass "isolated logins: ems_development owns *_dev databases and vhost ems-development; ems_staging owns *_staging and ems-staging"

# --- 3. Both environments side by side ----------------------------------------------------
step "Deploy development and staging together"
for env in "${ENVS[@]}"; do k apply -k "$HERE/$env" >/dev/null; done
for env in "${ENVS[@]}"; do
  for d in api-gateway identity-service notification-service ems-frontend; do
    if k -n "ems-$env" rollout status "deploy/$d" --timeout=600s >/dev/null; then pass "ems-$env/$d Ready"
    else fail "ems-$env/$d not Ready"; k -n "ems-$env" logs "deploy/$d" --tail=30 || true; fi
  done
done
for env in "${ENVS[@]}"; do
  for i in $(seq 1 60); do
    [[ "$(k -n "ems-$env" get gateway ems -o jsonpath='{.status.conditions[?(@.type=="Programmed")].status}')" == True ]] && break
    sleep 2
  done
  [[ "$(k -n "ems-$env" get httproute ems-frontend -o jsonpath='{.status.parents[0].conditions[?(@.type=="Accepted")].status}')" == True ]] \
    && pass "ems-$env Gateway programmed and HTTPRoute accepted by Traefik" || fail "ems-$env Gateway/HTTPRoute not accepted"
done

# --- 4. HTTPS login and refresh through the public ingress --------------------------------
step "TLS login/refresh through the ingress"
host() { echo "ems-$1.verify.test"; }
https() { # $1 env, rest curl args (path first)
  local env=$1 path=$2; shift 2
  curl -s --cacert "$WORK/tls.crt" --resolve "$(host "$env"):$HTTPS_PORT:127.0.0.1" "https://$(host "$env"):$HTTPS_PORT$path" "$@"
}
for i in $(seq 1 30); do [[ "$(https development /healthz -o /dev/null -w '%{http_code}')" == 200 ]] && break; sleep 2; done

loc=$(curl -s -o /dev/null -w '%{http_code} %{redirect_url}' --resolve "$(host staging):$HTTP_PORT:127.0.0.1" "http://$(host staging):$HTTP_PORT/auth")
[[ "$loc" == "301 https://$(host staging)/auth" ]] && pass "plain HTTP redirects to HTTPS ($loc)" || fail "HTTP redirect: $loc"
hsts=$(https staging /healthz -D - -o /dev/null | tr -d '\r' | grep -i '^strict-transport-security' || true)
[[ "$hsts" == *"max-age=31536000"* ]] && pass "HTTPS with the test certificate; staging sends $hsts" || fail "HSTS: '$hsts'"

verification_token() { # $1 email
  local t=""
  for _ in $(seq 1 30); do
    t=$(k -n ems-test-deps exec deploy/mailhog -- wget -qO- "http://127.0.0.1:8025/api/v2/search?kind=to&query=$1" 2>/dev/null | python3 -c '
import json, re, sys, quopri, urllib.parse
for m in json.load(sys.stdin).get("items", []):
    body = m["Content"]["Body"]
    if "quoted-printable" in "".join(m["Content"]["Headers"].get("Content-Transfer-Encoding", [""])).lower():
        body = quopri.decodestring(body.encode()).decode()
    t = re.search(r"token=([A-Za-z0-9_.~%-]+)", body)
    if t: print(urllib.parse.unquote(t.group(1))); break
') || true
    [[ -n "$t" ]] && { echo "$t"; return; }; sleep 2
  done
}
password='Verify-Passw0rd!'
declare -A EMAIL
for env in "${ENVS[@]}"; do
  EMAIL[$env]="$env-$(date +%s)@ems-verify.test"
  jar="$WORK/$env.cookies"; rm -f "$jar"
  code=$(https "$env" /api/auth/register -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
    -d "{\"email\":\"${EMAIL[$env]}\",\"username\":\"$env$(date +%s)\",\"password\":\"$password\"}")
  token=$(verification_token "${EMAIL[$env]}")
  vcode=$(https "$env" "/api/auth/verify?token=$token" -o /dev/null -w '%{http_code}')
  lcode=$(https "$env" /api/auth/login -c "$jar" -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
    -d "{\"email\":\"${EMAIL[$env]}\",\"password\":\"$password\"}")
  secure=$(grep -cE '^#HttpOnly_[^	]+	[^	]+	/	TRUE	.*(access|refresh)_token' "$jar" || true)
  me=$(https "$env" /api/auth/me -b "$jar" -o /dev/null -w '%{http_code}')
  old_refresh=$(awk '$6=="refresh_token"{print $7}' "$jar")
  rcode=$(https "$env" /api/auth/refresh -b "$jar" -c "$jar" -o /dev/null -w '%{http_code}' -X POST)
  new_refresh=$(awk '$6=="refresh_token"{print $7}' "$jar")
  me2=$(https "$env" /api/auth/me -b "$jar" -o /dev/null -w '%{http_code}')
  if [[ "$code" == 201 && -n "$token" && "$vcode" =~ ^20 && "$lcode" == 200 && "$secure" == 2 && "$me" == 200 \
    && "$rcode" == 200 && -n "$new_refresh" && "$new_refresh" != "$old_refresh" && "$me2" == 200 ]]; then
    pass "$env over HTTPS: register → mail → verify → login (2 Secure HttpOnly cookies) → /me → refresh (rotated) → /me"
  else
    fail "$env HTTPS auth flow: register=$code token=${token:+yes} verify=$vcode login=$lcode secure=$secure me=$me refresh=$rcode rotated=$([[ "$new_refresh" != "$old_refresh" ]] && echo yes) me2=$me2"
  fi
done

# --- 5. Environment isolation on shared servers ------------------------------------------
step "Development and staging do not read each other's data, messages or storage"
resp=$(https staging /api/auth/login -w ' %{http_code}' -X POST -H 'Content-Type: application/json' \
  -d "{\"email\":\"${EMAIL[development]}\",\"password\":\"$password\"}")
[[ "$resp" == *"User not found"*" 400" ]] && pass "a development account does not exist in staging (login → $resp)" || fail "dev account on staging: $resp"

psqlq() { k -n ems-test-deps exec deploy/postgres -- env PGPASSWORD="$3" psql -h 127.0.0.1 -U "$2" -d "$1" -tAc "${4:-SELECT 1}" 2>&1; }
out=$(psqlq identity_db_staging ems_development "$(dep development-db-password)" || true)
[[ "$out" == *"permission denied"* ]] && pass "development login cannot connect to identity_db_staging" || fail "dev → staging DB: $out"
out=$(psqlq identity_db_dev ems_staging "$(dep staging-db-password)" || true)
[[ "$out" == *"permission denied"* ]] && pass "staging login cannot connect to identity_db_dev" || fail "staging → dev DB: $out"
dev_in_dev=$(psqlq identity_db_dev ems_development "$(dep development-db-password)" "SELECT count(*) FROM users WHERE email='${EMAIL[development]}'")
dev_in_stg=$(psqlq identity_db_staging ems_staging "$(dep staging-db-password)" "SELECT count(*) FROM users WHERE email='${EMAIL[development]}'")
[[ "$dev_in_dev" == 1 && "$dev_in_stg" == 0 ]] && pass "the development user is stored in identity_db_dev only" || fail "user rows: dev=$dev_in_dev staging=$dev_in_stg"

perms=$(k -n ems-test-deps exec deploy/rabbitmq -- rabbitmqctl -q list_user_permissions ems_development | awk 'NR>1{print $1}' | tr '\n' ' ')
[[ "$perms" == "ems-development " ]] && pass "RabbitMQ: ems_development has permissions on vhost ems-development only" || fail "dev MQ permissions: $perms"
perms=$(k -n ems-test-deps exec deploy/rabbitmq -- rabbitmqctl -q list_user_permissions ems_staging | awk 'NR>1{print $1}' | tr '\n' ' ')
[[ "$perms" == "ems-staging " ]] && pass "RabbitMQ: ems_staging has permissions on vhost ems-staging only" || fail "staging MQ permissions: $perms"
for env in "${ENVS[@]}"; do
  q=$(k -n ems-test-deps exec deploy/rabbitmq -- rabbitmqctl -q list_queues -p "ems-$env" name consumers | awk 'NR>1 && $2>0' | wc -l)
  [[ "$q" -gt 0 ]] && pass "vhost ems-$env has its own $q consumed queues" || fail "no consumed queues in ems-$env"
done
# Registration sends a confirmation and a welcome mail; both must come from the account's own
# environment, and the confirmation exactly once (no second environment consumed the event).
mails() { k -n ems-test-deps exec deploy/mailhog -- wget -qO- "http://127.0.0.1:8025/api/v2/search?kind=to&query=$1" \
  | python3 -c 'import json,sys; i=json.load(sys.stdin)["items"]; print(sum(m["Content"]["Headers"]["Subject"][0].startswith("Confirm") for m in i), " ".join(sorted({m["Content"]["Headers"]["From"][0] for m in i})))'; }
for env in "${ENVS[@]}"; do
  read -r n from <<<"$(mails "${EMAIL[$env]}")"
  [[ "$n" == 1 && "$from" == "no-reply@$(host "$env")" ]] \
    && pass "$env's registration events were consumed only by $env's notification-service (1 confirmation, all mail from $from)" \
    || fail "$env mails: $n confirmations, from $from"
done

for env in "${ENVS[@]}"; do
  other=$([[ $env == development ]] && echo staging || echo development)
  out=$(k -n ems-test-deps exec "deploy/minio-$other" -- mc alias set probe http://127.0.0.1:9000 "ems_$env" "$(dep "$env-storage-password")" 2>&1 || true)
  [[ "$out" != *"successfully"* ]] && pass "$env storage credentials are rejected by $other's object storage" || fail "$env creds accepted by minio-$other"
done

# Network: pods carrying a service's labels reach their own environment's dependencies only.
runner() { # $1 namespace, $2 pod, $3 labels
  k -n "$1" delete pod "$2" --ignore-not-found --wait=true >/dev/null 2>&1 || true
  k -n "$1" run "$2" --image="$CURL_IMAGE" --restart=Never --labels="$3" \
    --overrides='{"spec":{"securityContext":{"runAsNonRoot":true,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"'"$2"'","image":"'"$CURL_IMAGE"'","command":["sleep","3600"],"securityContext":{"allowPrivilegeEscalation":false,"capabilities":{"drop":["ALL"]}}}]}}' >/dev/null
  k -n "$1" wait --for=condition=Ready "pod/$2" --timeout=120s >/dev/null
}
# curl exit code: 28 = the connection could not be opened (policy drop); anything else means a
# TCP connection was made (0 for HTTP peers, 52/56 for non-HTTP ones such as Redis).
tcp() { local rc=0; k -n "$1" exec "$2" -- curl -s -o /dev/null --connect-timeout 3 --max-time 6 "http://$3/" || rc=$?; echo "$rc"; }
runner ems-development as-storage "app.kubernetes.io/name=employee-service,app.kubernetes.io/component=domain-service"
runner ems-development as-identity "app.kubernetes.io/name=identity-service,app.kubernetes.io/component=domain-service"
D=ems-test-deps.svc.cluster.local
[[ "$(tcp ems-development as-storage "minio-development.$D:9000")" != 28 ]] \
  && pass "development storage user reaches minio-development" || fail "dev cannot reach its own storage"
[[ "$(tcp ems-development as-storage "minio-staging.$D:9000")" == 28 ]] && pass "development cannot open a connection to staging's object storage" || fail "dev reached minio-staging"
[[ "$(tcp ems-development as-identity "redis-development.$D:6379")" != 28 ]] && pass "development identity reaches its own Redis" || fail "dev cannot reach redis-development"
[[ "$(tcp ems-development as-identity "redis-staging.$D:6379")" == 28 ]] && pass "development cannot open a connection to staging's Redis" || fail "dev reached redis-staging"
[[ "$(tcp ems-development as-identity "api-gateway.ems-staging.svc.cluster.local:8080")" == 28 ]] && pass "development pods cannot reach staging's gateway" || fail "dev reached staging gateway"
[[ "$(tcp ems-development as-identity "example.com:443")" == 28 ]] && pass "egress to the internet is denied" || fail "internet egress allowed"

# --- 6. Public ingress exposes only the frontend -----------------------------------------
step "Internal services are unreachable from the public ingress"
for p in /actuator/health /actuator/prometheus /api/actuator/health; do
  c=$(https staging "$p" -o /dev/null -w '%{http_code}')
  [[ "$c" =~ ^(401|403|404)$ ]] && pass "public $p → $c" || fail "public $p → $c"
done
for h in api-gateway api-gateway.ems-staging.svc.cluster.local identity-service.ems-staging.svc.cluster.local; do
  c=$(curl -sk -o /dev/null -w '%{http_code}' -H "Host: $h" "https://127.0.0.1:$HTTPS_PORT/api/users")
  [[ "$c" == 404 ]] && pass "ingress has no route for Host: $h ($c)" || fail "Host $h → $c"
done
runner traefik intruder "app=intruder"
[[ "$(tcp traefik intruder "ems-frontend.ems-staging.svc.cluster.local:3000")" != 28 ]] && pass "ingress namespace reaches the frontend" || fail "ingress cannot reach frontend"
for t in api-gateway:8080 identity-service:8081 identity-service:18081 api-gateway:18080; do
  [[ "$(tcp traefik intruder "${t%%:*}.ems-staging.svc.cluster.local:${t##*:}")" == 28 ]] \
    && pass "ingress namespace cannot reach $t" || fail "ingress namespace reached $t"
done
# Forged X-Forwarded-For is discarded at the edge, so the gateway's per-client limit holds.
codes=$(for i in $(seq 1 60); do https staging /api/notifications -o /dev/null -w '%{http_code}\n' -H "X-Forwarded-For: 10.66.$((i / 200)).$((i % 200))"; done | sort | uniq -c | tr '\n' ' ')
[[ "$codes" == *" 429"* ]] && pass "60 requests with forged X-Forwarded-For share one client bucket ($codes)" || fail "forged XFF bypassed the rate limit: $codes"

echo
echo "passed: $PASS  failed: $FAIL"
[[ "$FAIL" == 0 ]]
