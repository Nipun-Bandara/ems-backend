#!/usr/bin/env bash
# End-to-end check of sealed configuration and signing keys (docs/secrets.md#verification) in a
# disposable kind cluster named ems-sealed. Never touches any other cluster or context.
#
#   deploy/platform/sealed-secrets/verify/verify.sh        # KEEP=1 leaves the cluster running
#
# Needs docker, kind >= 0.24, kubectl, openssl, python3 + PyYAML, the ems/api-gateway and
# ems/identity-service images (deploy/k8s/verify/verify.sh builds them), and network access for
# the pinned controller manifest, kubeseal, the controller image and the gitleaks image.
#
# Every credential here is generated per run into a temporary directory outside the repository
# and deleted at exit. Sealed output goes to .work/secrets (git-ignored), never deploy/secrets.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
PLATFORM="$ROOT/deploy/platform/sealed-secrets"
SEAL="$ROOT/deploy/secrets/seal.py"
PREFLIGHT="$ROOT/deploy/secrets/preflight.py"
CLUSTER=ems-sealed
CTX=kind-$CLUSTER
WORK="$HERE/.work"
NS=ems-staging
OTHER_NS=ems-development
GW_PORT=18089
ID_PORT=18081
GITLEAKS_IMAGE=zricethezav/gitleaks:v8.30.1
mkdir -p "$WORK"
rm -rf "$WORK/secrets" "$WORK"/*.token "$WORK"/*.refresh
VALUES=$(mktemp -d)
chmod 700 "$VALUES"
PLANTED="$ROOT/deploy/secrets/staging/zz-verify-plaintext.yaml"
LOG="$WORK/verify.log"
exec > >(tee "$LOG") 2>&1

export KUBECONFIG="$WORK/kubeconfig"
export EMS_SEALED_ROOT="$WORK/secrets"
k() { kubectl --context "$CTX" "$@"; }
PASSED=0; FAILED=0
pass() { PASSED=$((PASSED + 1)); echo "  PASS  $*"; }
fail() { FAILED=$((FAILED + 1)); echo "  FAIL  $*"; }
info() { echo "  INFO  $*"; }
step() { echo; echo "== $*"; }
PF_PIDS=()
cleanup() {
  for p in "${PF_PIDS[@]}"; do kill "$p" 2>/dev/null; done
  rm -f "$PLANTED"
  rm -rf "$VALUES"
  if [[ "${KEEP:-0}" != 1 ]]; then kind delete cluster --name "$CLUSTER" --kubeconfig "$KUBECONFIG" >/dev/null 2>&1; fi
}
trap cleanup EXIT
rand() { openssl rand -hex "${1:-24}" | tr -d '\n'; }
sha() { sha256sum | cut -c1-64; }

# --- helpers for the identity/gateway checks --------------------------------------------------
port_forward() { # service local:remote -> waits until it answers
  local svc=$1 ports=$2 i
  k -n "$NS" port-forward "svc/$svc" "$ports" >/dev/null 2>&1 &
  PF_PIDS+=($!)
  for i in $(seq 1 30); do curl -s -o /dev/null "http://127.0.0.1:${ports%%:*}/" && return 0; sleep 1; done
}
gw() { curl -s -m 15 "http://127.0.0.1:$GW_PORT$1" "${@:2}"; }
identity_kid() { # kid identity-service serves at its own JWKS endpoint (fresh port-forward: pods change)
  port_forward identity-service "$ID_PORT:8081" >/dev/null
  curl -s -m 10 "http://127.0.0.1:$ID_PORT/.well-known/jwks.json" | python3 -c 'import json,sys; print(",".join(k["kid"] for k in json.load(sys.stdin)["keys"]))'
  kill "${PF_PIDS[-1]}" 2>/dev/null
}
login() { # email password tokenfile refreshfile -> HTTP code; tokens go to files, never to output
  local body code
  body=$(gw /api/auth/login -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"$2\"}")
  code=${body##*$'\n'}
  python3 -c 'import json,sys; d=json.loads(sys.argv[1]); open(sys.argv[2],"w").write(d["token"]); open(sys.argv[3],"w").write(d["refreshToken"])' \
    "${body%$'\n'*}" "$3" "$4" 2>/dev/null
  echo "$code"
}
me() { gw /api/auth/me -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $(cat "$1")"; }
kid_of() { python3 -c 'import base64,json,sys; h=open(sys.argv[1]).read().split(".")[0]; print(json.loads(base64.urlsafe_b64decode(h+"="*(-len(h)%4)))["kid"])' "$1"; }
gateway_keys() { k -n "$NS" exec deploy/api-gateway -- cat /etc/ems/jwks/jwks.json 2>/dev/null | python3 -c 'import json,sys; print(",".join(sorted(k["kid"] for k in json.load(sys.stdin)["keys"])))' 2>/dev/null; }
wait_gateway_keys() { # expected sorted comma list, timeout s -> seconds waited
  local start=$SECONDS
  while (( SECONDS - start < $2 )); do [[ "$(gateway_keys)" == "$1" ]] && { echo $((SECONDS - start)); return 0; }; sleep 3; done
  return 1
}
secret_sha() { k -n "$1" get secret "$2" -o "jsonpath={.data.${3//./\\.}}" 2>/dev/null | base64 -d 2>/dev/null | sha; }
synced() { k -n "$1" get sealedsecret "$2" -o 'jsonpath={.status.conditions[?(@.type=="Synced")].status} {.status.conditions[?(@.type=="Synced")].message}' 2>/dev/null; }
apply_sealed() { k apply -k "$EMS_SEALED_ROOT/staging" >/dev/null; }
preflight_live() { python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints; }

# --- 0. repository checks ---------------------------------------------------------------------
step "Repository: no plaintext credential, secret scan, catalogue"
out=$(python3 "$PREFLIGHT" repo 2>&1); rc=$?
[[ $rc == 0 ]] && pass "preflight.py repo: catalogue matches every overlay; no plaintext Secret committed" || fail "preflight repo ($rc): $out"
printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: ems-redis\n  namespace: ems-staging\nstringData:\n  password: %s\n' "$(rand 20)" > "$PLANTED"
out=$(python3 "$PREFLIGHT" repo 2>&1); rc=$?
rm -f "$PLANTED"
[[ $rc == 1 && "$out" == *"plaintext Secret committed"*"zz-verify-plaintext.yaml"* ]] && pass "a plaintext Secret placed in deploy/secrets is refused by preflight.py" || fail "planted plaintext not caught ($rc)"
docker image inspect "$GITLEAKS_IMAGE" >/dev/null 2>&1 || docker pull -q "$GITLEAKS_IMAGE" >/dev/null
out=$(docker run --rm -v "$ROOT:/repo:ro" "$GITLEAKS_IMAGE" git /repo --config /repo/.gitleaks.toml \
  --gitleaks-ignore-path /repo/.gitleaksignore --redact --no-banner --exit-code 1 2>&1); rc=$?
[[ $rc == 0 ]] && pass "gitleaks over the full git history: $(grep -o '[0-9]* commits scanned' <<<"$out"), no leaks (reviewed findings in .gitleaksignore)" || fail "gitleaks history ($rc): $(tail -3 <<<"$out")"
for f in "$PLATFORM/controller/install.sh" "$PLATFORM/controller/keys.sh" "$0"; do bash -n "$f" || fail "bash -n $f"; done
python3 -m py_compile "$SEAL" "$PREFLIGHT" && pass "scripts parse (bash -n, py_compile)"

out=$(python3 "$PREFLIGHT" production 2>&1); rc=$?
missing=$(grep -c '^MISSING' <<<"$out")
[[ $rc == 1 && "$out" == *"endpoint REDIS_HOST"* && "$out" == *"endpoint STORAGE_ENDPOINT"* && "$out" == *"endpoint MAIL_HOST"* \
  && "$out" == *"egress to Redis"* && "$out" == *"sealing certificate"* && "$out" == *"ems-production/ems-redis"* \
  && "$out" == *"ems-production/identity-jwt"* && "$out" == *"ems-production/notification-smtp"* ]] \
  && pass "preflight.py production lists $missing missing prerequisites (placeholder Redis/storage/SMTP endpoints and egress, sealing certificate, key set, supplied Secrets) and exits 1" \
  || fail "production preflight ($rc): $out"

# --- 1. cluster and controller ----------------------------------------------------------------
step "Cluster and controller"
export PATH="$HOME/.local/bin:$PATH"
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --kubeconfig "$KUBECONFIG" --wait 120s >/dev/null
# shellcheck source=/dev/null
source "$PLATFORM/controller/versions.env"
for img in "$SEALED_SECRETS_CONTROLLER_IMAGE" ems/api-gateway:0.0.1-SNAPSHOT ems/identity-service:0.0.1-SNAPSHOT \
  postgres:17 redis:7-alpine rabbitmq:4.3.9-management; do
  docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img" >/dev/null || { echo "cannot get $img" >&2; exit 2; }
  kind load docker-image "$img" --name "$CLUSTER" >/dev/null 2>&1
done
mkdir -p "$WORK/cache"
out=$("$PLATFORM/controller/install.sh" --cache "$WORK/cache" 2>&1) && pass "controller $SEALED_SECRETS_VERSION installed from its checksum-pinned manifest" || fail "install: $out"
mkdir -p "$WORK/tampered" && sed 's/replicas: 1/replicas: 2/' "$WORK/cache/controller.yaml" > "$WORK/tampered/controller.yaml"
out=$("$PLATFORM/controller/install.sh" --cache "$WORK/tampered" 2>&1); rc=$?
[[ $rc != 0 && "$out" == *"checksum mismatch"* ]] && pass "a modified controller manifest is refused before anything is applied" || fail "tamper: $rc $out"
"$PLATFORM/controller/install.sh" --cache "$WORK/cache" >/dev/null 2>&1 && pass "install.sh is re-runnable" || fail "rerun"
args=$(k -n kube-system get deploy sealed-secrets-controller -o jsonpath='{.spec.template.spec.containers[0].args}')
[[ "$args" == *"--key-renew-period=0"* ]] && pass "automatic key renewal off (keys change only by the documented rotation)" || fail "args: $args"
keys=$(k -n kube-system get secret -l sealedsecrets.bitnami.com/sealed-secrets-key -o name | wc -l)
[[ $keys == 1 ]] && pass "one sealing key generated by the controller" || fail "sealing keys: $keys"

# --- 2. sealing for the intended namespace ----------------------------------------------------
step "Sealing with the cluster's actual certificate; strict scope"
k create namespace "$NS" --dry-run=client -o yaml | k apply -f - >/dev/null
k create namespace "$OTHER_NS" --dry-run=client -o yaml | k apply -f - >/dev/null
out=$(python3 "$SEAL" fetch-cert staging --context "$CTX" 2>&1) && pass "fetch-cert staging: $out" || fail "fetch-cert: $out"
out=$(python3 "$SEAL" fetch-cert staging --context no-such-context 2>&1); rc=$?
[[ $rc == 2 && "$out" == *"not found"* ]] && pass "fetch-cert refuses an unknown context (no sealing for the wrong cluster)" || fail "bad context: $rc $out"

rand 32 > "$VALUES/canary"
canary_sha=$(sha < "$VALUES/canary")
KUBESEAL=$(python3 -c "import sys; sys.path.insert(0, '$ROOT/deploy/secrets'); import seal; print(seal.kubeseal())")
k -n "$NS" create secret generic ems-sealing-canary --from-file=value="$VALUES/canary" --dry-run=client -o json \
  | "$KUBESEAL" --cert "$EMS_SEALED_ROOT/staging/sealing-cert.pem" --scope strict --format yaml > "$WORK/canary.yaml"
grep -q "$(cat "$VALUES/canary")" "$WORK/canary.yaml" && fail "canary value visible in the SealedSecret" || pass "the SealedSecret holds ciphertext only (value absent from the file)"
k apply -f "$WORK/canary.yaml" >/dev/null
for _ in $(seq 1 30); do [[ "$(secret_sha "$NS" ems-sealing-canary value)" == "$canary_sha" ]] && break; sleep 1; done
[[ "$(secret_sha "$NS" ems-sealing-canary value)" == "$canary_sha" ]] && pass "harmless test secret decrypted in its intended namespace $NS (value digest matches)" || fail "canary not decrypted: $(synced "$NS" ems-sealing-canary)"
python3 -c 'import sys,yaml; d=yaml.safe_load(open(sys.argv[1])); d["metadata"]["namespace"]=sys.argv[2]; print(yaml.safe_dump(d))' "$WORK/canary.yaml" "$OTHER_NS" | k apply -f - >/dev/null
python3 -c 'import sys,yaml; d=yaml.safe_load(open(sys.argv[1])); d["metadata"]["name"]="ems-sealing-canary-copy"; print(yaml.safe_dump(d))' "$WORK/canary.yaml" | k apply -f - >/dev/null
for _ in $(seq 1 30); do [[ "$(synced "$OTHER_NS" ems-sealing-canary)" == False* && "$(synced "$NS" ems-sealing-canary-copy)" == False* ]] && break; sleep 1; done
s1=$(synced "$OTHER_NS" ems-sealing-canary); s2=$(synced "$NS" ems-sealing-canary-copy)
if [[ "$s1" == False* ]] && ! k -n "$OTHER_NS" get secret ems-sealing-canary >/dev/null 2>&1; then
  pass "the same SealedSecret copied to $OTHER_NS is refused and creates no Secret (${s1:6:60})"
else fail "copy to $OTHER_NS: '$s1'"; fi
if [[ "$s2" == False* ]] && ! k -n "$NS" get secret ems-sealing-canary-copy >/dev/null 2>&1; then
  pass "renamed within $NS it is refused too (strict scope binds name and namespace)"
else fail "renamed copy: '$s2'"; fi
k -n "$OTHER_NS" delete sealedsecret ems-sealing-canary >/dev/null; k -n "$NS" delete sealedsecret ems-sealing-canary-copy >/dev/null

# --- 3. preflight against the empty environment -----------------------------------------------
step "Preflight before anything is sealed"
out=$(preflight_live 2>&1); rc=$?
required=$(python3 -c "import sys; sys.path.insert(0, '$ROOT/deploy/secrets'); import seal; print(sum(e['is_required'] for e in seal.entries(seal.load_catalogue(), 'staging')))")
live_missing=$(grep -c "^MISSING  staging@$CTX: ems-staging/" <<<"$out")
[[ $rc == 1 && $(grep -c "^MISSING  staging@$CTX: " <<<"$out") -ge $required && "$out" == *"configmap identity-jwks and secret identity-jwt"* ]] \
  && pass "preflight --context reports all $required required staging Secrets absent from the cluster ($live_missing in $NS; the rest in the database and broker namespaces) plus the key set, and exits 1" \
  || fail "empty preflight ($rc): $(grep -c '^MISSING' <<<"$out") missing of $required"

# --- 4. the services' Secrets, sealed and applied ---------------------------------------------
step "Identity and gateway on sealed Secrets"
mkdir -p "$VALUES/identity-service-db" "$VALUES/identity-rabbitmq" "$VALUES/ems-redis"
printf ems_staging > "$VALUES/identity-service-db/username"; rand > "$VALUES/identity-service-db/password"
printf ems > "$VALUES/identity-rabbitmq/username"; rand > "$VALUES/identity-rabbitmq/password"
rand > "$VALUES/ems-redis/password"; rand > "$VALUES/postgres-admin"
out=$(python3 "$SEAL" jwt-keygen staging --out "$VALUES" 2>&1) || fail "jwt-keygen: $out"
KID_A=$(python3 "$SEAL" jwks staging list)
info "signing key A: kid $KID_A"
out=$(python3 "$SEAL" seal staging identity-service-db identity-rabbitmq ems-redis identity-jwt --from "$VALUES" 2>&1) \
  && pass "seal.py sealed 4 Secrets (values read from files outside the repository): $(grep -c '^sealed' <<<"$out") files" || fail "seal: $out"
out=$(python3 "$SEAL" seal staging ems-redis --from "$WORK" 2>&1); rc=$?
[[ $rc == 2 && "$out" == *"inside the repository"* ]] && pass "seal.py refuses a values directory inside the repository" || fail "inside-repo values: $rc $out"
leaked=0
for f in "$VALUES"/identity-service-db/password "$VALUES"/identity-rabbitmq/password "$VALUES"/ems-redis/password; do
  grep -rqF "$(cat "$f")" "$EMS_SEALED_ROOT" && leaked=1
done
grep -rqF "$(sed -n 2p "$VALUES/identity-jwt/jwt-private.pem")" "$EMS_SEALED_ROOT" && leaked=1
[[ $leaked == 0 ]] && pass "no value or private-key line appears in the sealed output or key set" || fail "a value appears in sealed output"
mkdir -p "$WORK/glscan/deploy/secrets/staging" && cp -r "$EMS_SEALED_ROOT/staging/sealed" "$WORK/glscan/deploy/secrets/staging/"
out=$(docker run --rm -v "$WORK/glscan:/repo:ro" -v "$ROOT/.gitleaks.toml:/c.toml:ro" "$GITLEAKS_IMAGE" dir /repo --config /c.toml --redact --no-banner --exit-code 1 2>&1); rc=$?
[[ $rc == 0 ]] && pass "gitleaks accepts the SealedSecrets at their committed path (ciphertext allowlisted there only)" || fail "gitleaks on sealed output: $(tail -2 <<<"$out")"
rm -rf "$WORK/glscan"

k create namespace ems-test-deps --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-test-deps create secret generic test-deps --from-file=postgres-password="$VALUES/postgres-admin" \
  --from-file=redis-password="$VALUES/ems-redis/password" --from-file=rabbitmq-password="$VALUES/identity-rabbitmq/password" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
k apply -f "$HERE/deps.yaml" >/dev/null
k -n ems-test-deps rollout status deploy/postgres deploy/redis deploy/rabbitmq --timeout=300s >/dev/null || fail "deps not ready"
{ printf "CREATE ROLE ems_staging LOGIN PASSWORD '%s';\n" "$(cat "$VALUES/identity-service-db/password")"
  echo "CREATE DATABASE identity_db_staging OWNER ems_staging;"; } | k -n ems-test-deps exec -i deploy/postgres -- psql -q -U admin -v ON_ERROR_STOP=1 >/dev/null \
  && info "throwaway database identity_db_staging owned by the sealed login"

apply_sealed
k -n "$NS" get configmap identity-jwks >/dev/null 2>&1 && pass "published key set applied as ConfigMap identity-jwks (kid $KID_A)" || fail "identity-jwks missing"
for s in identity-jwt identity-service-db identity-rabbitmq ems-redis; do
  for _ in $(seq 1 30); do k -n "$NS" get secret "$s" >/dev/null 2>&1 && break; sleep 1; done
done
ok=1
for pair in identity-service-db:password identity-rabbitmq:password ems-redis:password; do
  [[ "$(secret_sha "$NS" "${pair%%:*}" "${pair#*:}")" == "$(sha < "$VALUES/${pair%%:*}/${pair#*:}")" ]] || ok=0
done
[[ "$(secret_sha "$NS" identity-jwt jwt-private.pem)" == "$(sha < "$VALUES/identity-jwt/jwt-private.pem")" ]] || ok=0
[[ $ok == 1 ]] && pass "the controller decrypted all four into $NS with the exact values sealed" || fail "decrypted values differ"

kubectl kustomize "$HERE/app/staging" | python3 -c '
import sys, yaml
docs = [d for d in yaml.safe_load_all(sys.stdin) if d and not d["apiVersion"].startswith("gateway.networking.k8s.io")]
print(yaml.safe_dump_all(docs))' | k apply -f - >/dev/null
start=$SECONDS
k -n "$NS" rollout status deploy/identity-service deploy/api-gateway --timeout=600s >/dev/null \
  && pass "identity-service and api-gateway Available on sealed Secrets in $((SECONDS - start))s" \
  || { fail "services not ready"; k -n "$NS" get pods; k -n "$NS" logs deploy/identity-service --tail=30; exit 1; }
jwks_uri=$(k -n "$NS" get deploy api-gateway -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="JWKS_URI")].value}')
[[ "$jwks_uri" == file:* && "$(gateway_keys)" == "$KID_A" ]] && pass "gateway verifies against the mounted key set ($jwks_uri: $KID_A)" || fail "gateway key set: $jwks_uri $(gateway_keys)"

port_forward api-gateway "$GW_PORT:8080"
email="sealed-$(date +%s)@ems-verify.test"; password='Verify-Passw0rd!'
code=$(gw /api/auth/register -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"username\":\"sealed$(date +%s)\",\"password\":\"$password\"}")
echo "UPDATE users SET email_verified_at = now() WHERE email = '$email';" \
  | k -n ems-test-deps exec -i deploy/postgres -- psql -q -U admin -d identity_db_staging >/dev/null
lcode=$(login "$email" "$password" "$WORK/a.token" "$WORK/a.refresh")
kid_a=$(kid_of "$WORK/a.token" 2>/dev/null)
served=$(identity_kid)
if [[ "$code" == 201 && "$lcode" == 200 && "$kid_a" == "$KID_A" && "$served" == "$KID_A" && "$(me "$WORK/a.token")" == 200 ]]; then
  pass "register → login → /me through the gateway; token kid $kid_a = seal.py's RFC 7638 kid = identity's JWKS"
else fail "auth flow: register=$code login=$lcode kid=$kid_a served=$served"; fi
noauth=$(gw /api/auth/me -o /dev/null -w '%{http_code}')
[[ "$noauth" == 401 ]] && pass "without a token the gateway answers 401 (it is the gateway that verifies)" || fail "unauthenticated /me: $noauth"
redis_keys() { k -n ems-test-deps exec deploy/redis -- sh -c "REDISCLI_AUTH=\"\$REDIS_PASSWORD\" redis-cli --scan --pattern '$1'" 2>/dev/null | wc -l; }
[[ $(redis_keys 'rt:*') -ge 1 && $(redis_keys 'rl:*') -ge 1 ]] \
  && pass "Redis requires a password; identity (refresh-token rows) and gateway (rate-limit counters) authenticate with sealed ems-redis" \
  || fail "redis keys rt=$(redis_keys 'rt:*') rl=$(redis_keys 'rl:*')"

# --- 5. restart keeps the signing identity ----------------------------------------------------
step "Identity restart preserves the signing key"
k -n "$NS" rollout restart deploy/identity-service >/dev/null
k -n "$NS" rollout status deploy/identity-service --timeout=300s >/dev/null
served=$(identity_kid)
lcode=$(login "$email" "$password" "$WORK/a2.token" "$WORK/a2.refresh")
if [[ "$served" == "$KID_A" && "$(kid_of "$WORK/a2.token")" == "$KID_A" && "$(me "$WORK/a.token")" == 200 ]]; then
  pass "after a rolling restart identity still signs with kid $KID_A, and the token issued before the restart is accepted"
else fail "restart: served=$served new=$(kid_of "$WORK/a2.token") old-token=$(me "$WORK/a.token")"; fi
rcode=$(gw /api/auth/refresh -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$(cat "$WORK/a2.refresh")\"}")
[[ "$rcode" == 200 ]] && pass "a refresh token issued before the restart is still honoured (key unchanged)" || fail "refresh after restart: $rcode"
# Two more sessions signed with A, each refresh token spent once only (a second use is a replay).
login "$email" "$password" "$WORK/a3.token" "$WORK/a3.refresh" >/dev/null
login "$email" "$password" "$WORK/a4.token" "$WORK/a4.refresh" >/dev/null

# --- 6. key rotation rehearsal ----------------------------------------------------------------
step "Signing-key rotation with overlap"
mv "$VALUES/identity-jwt" "$VALUES/identity-jwt-A"
out=$(python3 "$SEAL" jwt-keygen staging --out "$VALUES" 2>&1) || fail "jwt-keygen B: $out"
KID_B=$(python3 "$SEAL" jwks staging list | grep -vx "$KID_A")
info "1. new key B: kid $KID_B; key set now {A, B}"
apply_sealed
waited=$(wait_gateway_keys "$(printf '%s\n' "$KID_A" "$KID_B" | sort | paste -sd,)" 180) \
  && pass "2. key set {A, B} published; the running gateway saw it after ${waited}s without a restart" || fail "gateway did not see {A,B}: $(gateway_keys)"
out=$(python3 "$SEAL" seal staging identity-jwt --from "$VALUES" 2>&1) || fail "seal B: $out"
apply_sealed
want=$(sha < "$VALUES/identity-jwt/jwt-public.pem")
for _ in $(seq 1 30); do [[ "$(secret_sha "$NS" identity-jwt jwt-public.pem)" == "$want" ]] && break; sleep 1; done
k -n "$NS" rollout restart deploy/identity-service >/dev/null
k -n "$NS" rollout status deploy/identity-service --timeout=300s >/dev/null
served=$(identity_kid)
lcode=$(login "$email" "$password" "$WORK/b.token" "$WORK/b.refresh")
[[ "$served" == "$KID_B" && "$(kid_of "$WORK/b.token")" == "$KID_B" ]] && pass "3. identity re-sealed and restarted: it now signs with kid $KID_B" || fail "switch: served=$served token=$(kid_of "$WORK/b.token")"
ma=$(me "$WORK/a.token"); mb=$(me "$WORK/b.token")
[[ "$ma" == 200 && "$mb" == 200 ]] && pass "4. overlap: the unexpired token signed with A (/me $ma) and the new one signed with B (/me $mb) are both accepted" || fail "overlap: A=$ma B=$mb"
refresh() { # refreshfile newtokenfile -> HTTP code
  local body code
  body=$(gw /api/auth/refresh -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$(cat "$1")\"}")
  code=${body##*$'\n'}
  python3 -c 'import json,sys; open(sys.argv[2],"w").write(json.loads(sys.argv[1])["refreshToken"])' "${body%$'\n'*}" "$2" 2>/dev/null
  echo "$code"
}
rcode=$(refresh "$WORK/a3.refresh" "$WORK/a3b.refresh")
[[ "$(kid_of "$WORK/a3.refresh")" == "$KID_A" && "$rcode" == 200 && "$(kid_of "$WORK/a3b.refresh")" == "$KID_B" ]] \
  && pass "4b. a refresh token signed with A is honoured while A is published, and the new refresh token is signed with B" \
  || fail "refresh with A during overlap: $rcode (new kid $(kid_of "$WORK/a3b.refresh" 2>/dev/null))"

out=$(python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints 2>&1)
[[ "$out" == *"OK       staging@$CTX: identity's signing key is in the published key set"* ]] && pass "preflight confirms identity's current key (B) is published" || fail "preflight kid check: $(grep 'signing key' <<<"$out")"
k -n "$NS" create configmap identity-jwks --from-literal=jwks.json="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); d["keys"]=[x for x in d["keys"] if x["kid"]==sys.argv[2]]; print(json.dumps(d))' "$EMS_SEALED_ROOT/staging/jwks.json" "$KID_A")" \
  --dry-run=client -o yaml | k apply -f - >/dev/null
out=$(python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints 2>&1)
[[ "$out" == *"FAIL     staging@$CTX: identity's signing key is in the published key set"* ]] && pass "preflight catches a key set that lacks identity's signing key (FAIL before release)" || fail "mismatch not caught"
apply_sealed

# The guard, on a throwaway copy of the key set holding only B.
mkdir -p "$WORK/guard/staging" && python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); d["keys"]=[x for x in d["keys"] if x["kid"]==sys.argv[2]]; json.dump(d, open(sys.argv[3],"w"))' \
  "$EMS_SEALED_ROOT/staging/jwks.json" "$KID_B" "$WORK/guard/staging/jwks.json"
out=$(EMS_SEALED_ROOT="$WORK/guard" python3 "$SEAL" jwks staging retire "$KID_B" 2>&1); rc=$?
[[ $rc == 2 && "$out" == *"refusing to remove the last published key"* ]] && pass "seal.py refuses to retire the last published key" || fail "last-key guard: $rc $out"
rm -rf "$WORK/guard"
out=$(python3 "$SEAL" jwks staging retire "$KID_A" 2>&1) && info "$out" || fail "retire A: $out"
apply_sealed
start=$SECONDS; ra=""; rb_ok=1
while (( SECONDS - start < 600 )); do
  ra=$(me "$WORK/a.token"); [[ "$(me "$WORK/b.token")" == 200 ]] || rb_ok=0
  [[ "$ra" == 401 ]] && break; sleep 10
done
if [[ "$ra" == 401 && $rb_ok == 1 ]]; then
  pass "5. A retired: a token signed with A is refused $((SECONDS - start))s after the change (kubelet sync + the gateway's 5-minute key cache); B tokens stayed valid throughout"
else fail "retire: A=$ra B-ok=$rb_ok after $((SECONDS - start))s"; fi
rcode=$(refresh "$WORK/a4.refresh" "$WORK/a4b.refresh")
[[ "$rcode" == 401 ]] && pass "6. after retirement identity refuses a refresh token signed with A ($rcode)" || fail "refresh with retired A: $rcode"

# --- 7. sealing-key backup and restore --------------------------------------------------------
step "Controller key backup and restore"
"$PLATFORM/controller/keys.sh" backup "$WORK/sealing-keys.json" >/dev/null 2>&1 && [[ $(stat -c %a "$WORK/sealing-keys.json") == 600 ]] \
  && pass "keys.sh backup wrote the sealing key (mode 600)" || fail "backup"
k -n kube-system delete deploy sealed-secrets-controller --wait=true >/dev/null
k -n kube-system delete secret -l sealedsecrets.bitnami.com/sealed-secrets-key >/dev/null
k -n "$NS" delete secret ems-sealing-canary identity-jwt >/dev/null
info "disaster: controller, its key and two decrypted Secrets deleted"
"$PLATFORM/controller/keys.sh" restore "$WORK/sealing-keys.json" >/dev/null 2>&1 || fail "restore"
"$PLATFORM/controller/install.sh" --cache "$WORK/cache" >/dev/null 2>&1 || fail "reinstall"
for _ in $(seq 1 60); do k -n "$NS" get secret ems-sealing-canary identity-jwt >/dev/null 2>&1 && break; sleep 2; done
keys=$(k -n kube-system get secret -l sealedsecrets.bitnami.com/sealed-secrets-key -o name | wc -l)
if [[ "$(secret_sha "$NS" ems-sealing-canary value)" == "$canary_sha" && "$(secret_sha "$NS" identity-jwt jwt-public.pem)" == "$want" && $keys == 1 ]]; then
  pass "key restored before reinstalling: no new key was generated, and the controller re-created both Secrets from the committed SealedSecrets"
else fail "restore: canary=$(synced "$NS" ems-sealing-canary) keys=$keys"; fi
out=$(python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints 2>&1)
[[ "$out" == *"OK       staging@$CTX: cluster sealing key matches sealing-cert.pem"* ]] && pass "the restored cluster still matches the committed sealing certificate" || fail "cert after restore: $(grep 'sealing key matches' <<<"$out")"
k -n "$NS" rollout restart deploy/identity-service >/dev/null; k -n "$NS" rollout status deploy/identity-service --timeout=300s >/dev/null
[[ "$(identity_kid)" == "$KID_B" ]] && pass "identity restarted on the restored Secret keeps kid $KID_B" || fail "identity after restore"

step "Sealing-key rotation"
k -n kube-system set env deploy/sealed-secrets-controller SEALED_SECRETS_KEY_CUTOFF_TIME="$(date -R)" >/dev/null
k -n kube-system rollout status deploy/sealed-secrets-controller --timeout=300s >/dev/null
sleep 5
keys=$(k -n kube-system get secret -l sealedsecrets.bitnami.com/sealed-secrets-key -o name | wc -l)
out=$(python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints 2>&1)
[[ $keys == 2 && "$out" == *"FAIL     staging@$CTX: cluster sealing key matches sealing-cert.pem"* ]] \
  && pass "a cutoff time makes the controller add a second key; preflight flags the committed certificate as outdated" || fail "rotation: keys=$keys"
k -n "$NS" delete secret ems-sealing-canary >/dev/null
for _ in $(seq 1 30); do [[ "$(secret_sha "$NS" ems-sealing-canary value)" == "$canary_sha" ]] && break; sleep 1; done
[[ "$(secret_sha "$NS" ems-sealing-canary value)" == "$canary_sha" ]] && pass "SealedSecrets made with the old key still decrypt (old key kept)" || fail "old ciphertext after rotation"
python3 "$SEAL" fetch-cert staging --context "$CTX" >/dev/null && python3 "$SEAL" seal staging ems-redis --from "$VALUES" >/dev/null && apply_sealed
k -n "$NS" delete secret ems-redis >/dev/null
for _ in $(seq 1 30); do [[ "$(secret_sha "$NS" ems-redis password)" == "$(sha < "$VALUES/ems-redis/password")" ]] && break; sleep 1; done
out=$(python3 "$PREFLIGHT" staging --context "$CTX" --skip-endpoints 2>&1)
[[ "$(secret_sha "$NS" ems-redis password)" == "$(sha < "$VALUES/ems-redis/password")" && "$out" == *"OK       staging@$CTX: cluster sealing key matches sealing-cert.pem"* ]] \
  && pass "after fetch-cert, a value re-sealed with the new key decrypts and the certificate matches again" || fail "re-seal after rotation"
out=$("$PLATFORM/controller/keys.sh" backup "$WORK/sealing-keys.json" 2>&1)
[[ "$out" == *"2 key(s)"* ]] && pass "keys.sh backup now holds both keys" || fail "backup after rotation: $out"

# --- 8. final preflight and leak check --------------------------------------------------------
step "Preflight and leak check"
out=$(preflight_live 2>&1); rc=$?
okl=$(grep -cE "^OK +staging@$CTX: ems-staging/(identity-jwt|identity-service-db|identity-rabbitmq|ems-redis)( |$)" <<<"$out")
[[ $rc == 1 && $okl == 4 ]] && pass "preflight: the 4 sealed Secrets are OK; it still lists $(grep -c '^MISSING' <<<"$out") Secrets this test did not create and exits 1" || fail "final preflight ($rc, ok=$okl)"
leaked=0
for f in $(find "$VALUES" -type f); do
  v=$(grep -v -- '-----' "$f" | head -1); [[ ${#v} -ge 16 ]] || continue
  grep -qF "$v" "$LOG" && leaked=1
  (cd "$ROOT" && git ls-files -co --exclude-standard -z | xargs -0 grep -lF "$v" 2>/dev/null) | grep -q . && leaked=1
done
[[ $leaked == 0 ]] && pass "no generated value or private-key line appears in this run's output or in any committable file" || fail "a generated value leaked"

echo
echo "== $PASSED passed, $FAILED failed"
[[ $FAILED == 0 ]]
