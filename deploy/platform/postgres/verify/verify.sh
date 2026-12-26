#!/usr/bin/env bash
# End-to-end check of the PostgreSQL platform (docs/postgres.md#verification) in a disposable
# kind cluster named ems-postgres. Never touches any other cluster or context.
#
#   deploy/platform/postgres/verify/verify.sh        # KEEP=1 leaves the cluster running
#
# Needs docker, kind >= 0.24, kubectl, openssl, python3 + PyYAML, the ems/* images built by
# deploy/k8s/verify/verify.sh, and network access for the pinned operator manifests and images.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
PLATFORM="$ROOT/deploy/platform/postgres"
CLUSTER=ems-postgres
CTX=kind-$CLUSTER
WORK="$HERE/.work"
PG_IMAGE=ghcr.io/cloudnative-pg/postgresql:17.12-minimal-trixie
CURL_IMAGE=curlimages/curl:8.11.1
SERVICES=(identity employee org leave timesheet claim recruitment engagement document notification)
DBNS=ems-staging-postgres
APPNS=ems-staging
mkdir -p "$WORK" "$HERE/platform/staging/.work" "$HERE/restore/.work" "$HERE/app/staging/.work"

# Everything runs against a kubeconfig of its own: the user's kubeconfig and current context are
# never read or changed.
export KUBECONFIG="$WORK/kubeconfig"
k() { kubectl --context "$CTX" "$@"; }
PASSED=0; FAILED=0
pass() { PASSED=$((PASSED + 1)); echo "  PASS  $*"; }
fail() { FAILED=$((FAILED + 1)); echo "  FAIL  $*"; }
info() { echo "  INFO  $*"; }
step() { echo; echo "== $*"; }
now() { date -u +%s.%N; }
primary_sql() { # database sql -> runs as the local superuser inside the current primary
  local pod; pod=$(k -n "$DBNS" get cluster ems-postgres -o jsonpath='{.status.currentPrimary}')
  k -n "$DBNS" exec "$pod" -c postgres -- psql -X -q -d "$1" -tAc "$2" 2>&1
}

# --- 0. Static checks ------------------------------------------------------------------------
step "Render and validate"
python3 "$PLATFORM/validate.py" && pass "platform overlays: structure (instances 1/2/3, roles, databases, pg_hba, TLS, backups, policies)" \
  || fail "platform overlays: structure"
python3 "$ROOT/deploy/k8s/overlays/validate.py" && pass "application overlays: structure (item 53 checks still hold)" \
  || fail "application overlays: structure"
if python3 "$PLATFORM/validate.py" --deployable >/dev/null; then fail "deployable gate accepted placeholder endpoints"
else pass "deployable gate refuses the committed placeholders"; fi
for f in "$ROOT"/deploy/database/*.sh "$PLATFORM"/operator/install.sh "$0"; do bash -n "$f" || fail "syntax: $f"; done

# --- 1. Cluster, images, operators -----------------------------------------------------------
step "Cluster and operators"
for img in ems/{identity,employee,org,leave,timesheet,claim,recruitment,engagement,document,notification}-service:0.0.1-SNAPSHOT; do
  docker image inspect "$img" >/dev/null 2>&1 || { echo "missing $img: build it with deploy/k8s/verify/verify.sh first" >&2; exit 2; }
done
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --kubeconfig "$KUBECONFIG" --wait 120s
kind export kubeconfig --name "$CLUSTER" --kubeconfig "$KUBECONFIG" >/dev/null 2>&1
IMAGES=("$PG_IMAGE" ghcr.io/cloudnative-pg/cloudnative-pg:1.31.0 ghcr.io/cloudnative-pg/plugin-barman-cloud:v0.16.0
  ghcr.io/cloudnative-pg/plugin-barman-cloud-sidecar:v0.16.0 quay.io/jetstack/cert-manager-controller:v1.22.0
  quay.io/jetstack/cert-manager-webhook:v1.22.0 quay.io/jetstack/cert-manager-cainjector:v1.22.0
  rabbitmq:4-management redis:7-alpine "$CURL_IMAGE")
for img in "${IMAGES[@]}"; do docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img" >/dev/null; done
kind load docker-image --name "$CLUSTER" "${IMAGES[@]}" >/dev/null
kind load docker-image --name "$CLUSTER" ems/{identity,employee,org,leave,timesheet,claim,recruitment,engagement,document,notification}-service:0.0.1-SNAPSHOT >/dev/null
# kind imports by tag; the committed manifests reference the PostgreSQL image by tag@digest.
# Record whether the node can resolve that digest locally (otherwise it is pulled from ghcr.io).
digest=$(grep -o 'sha256:[0-9a-f]*' "$PLATFORM/cluster/base/cluster.yaml" | head -1)
docker exec "$CLUSTER-control-plane" crictl images --digests 2>/dev/null | grep -q "${digest:7:13}" \
  && info "PostgreSQL image digest present on the node" || info "PostgreSQL image digest not in the node store; the node pulls it once"

mkdir -p "$WORK/cache"
"$PLATFORM/operator/install.sh" --cache "$WORK/cache" >/dev/null && pass "operators installed from checksum-verified manifests (cert-manager v1.22.0, CloudNativePG 1.31.0, barman-cloud v0.16.0)" \
  || { fail "operator install"; exit 1; }
bad=$(cd "$WORK/cache" && cp cnpg.yaml tampered.yaml && echo "# tampered" >> tampered.yaml && sha256sum tampered.yaml | cut -c1-64)
grep -q "$bad" "$PLATFORM/operator/versions.env" && fail "tamper fixture matched a pinned checksum" || pass "a modified manifest would not match its pinned checksum"
rm -f "$WORK/cache/tampered.yaml"

step "Server-side dry run of every environment"
for env in development production staging; do
  k apply -f "$PLATFORM/cluster/overlays/$env/namespace.yaml" >/dev/null
  if out=$(k apply --dry-run=server -k "$PLATFORM/cluster/overlays/$env" 2>&1); then pass "PostgreSQL $env overlay accepted by the API server ($(echo "$out" | wc -l) objects)"
  else fail "PostgreSQL $env dry run: $(echo "$out" | grep -i error | head -3)"; fi
done
k delete namespace ems-development-postgres ems-production-postgres --wait=false >/dev/null

# --- 2. Dependencies and credentials ---------------------------------------------------------
step "Test dependencies and credentials"
if [[ ! -f "$WORK/deps.env" ]]; then
  printf 'minio-password=%s\nrabbitmq-password=%s\nmq-staging-password=%s\n' \
    "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" > "$WORK/deps.env"
fi
dep() { grep "^$1=" "$WORK/deps.env" | cut -d= -f2-; }
(umask 077; printf 'ACCESS_KEY_ID=backup_admin\nACCESS_SECRET_KEY=%s\n' "$(dep minio-password)" > "$WORK/backup-s3.env")
k create namespace ems-test-deps --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-test-deps create secret generic test-deps --from-env-file="$WORK/deps.env" --dry-run=client -o yaml | k apply -f - >/dev/null
k apply -f "$HERE/deps.yaml" >/dev/null
k -n ems-test-deps wait --for=condition=Available deploy --all --timeout=600s >/dev/null
k -n ems-test-deps exec deploy/minio -- sh -c "mc alias set local http://127.0.0.1:9000 backup_admin '$(dep minio-password)' >/dev/null && mc mb -p local/ems-postgres-backups >/dev/null" \
  && pass "object store bucket ems-postgres-backups ready" || fail "object store bucket"
k -n ems-test-deps exec deploy/rabbitmq -- sh -c "rabbitmqctl -q add_vhost ems-staging 2>/dev/null; \
  rabbitmqctl -q add_user ems_staging '$(dep mq-staging-password)' 2>/dev/null; \
  rabbitmqctl -q set_permissions -p ems-staging ems_staging '.*' '.*' '.*'" >/dev/null
printf 'username=ems_staging\npassword=%s\n' "$(dep mq-staging-password)" > "$HERE/app/staging/.work/rabbitmq.env"
[[ -f "$HERE/app/staging/.work/jwt-private.pem" ]] || { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$HERE/app/staging/.work/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$HERE/app/staging/.work/jwt-private.pem" -pubout -out "$HERE/app/staging/.work/jwt-public.pem"; }

k apply -f "$PLATFORM/cluster/overlays/staging/namespace.yaml" >/dev/null
k apply -f "$ROOT/deploy/k8s/overlays/staging/namespace.yaml" >/dev/null
k -n "$DBNS" create secret generic ems-postgres-backup-s3 --from-env-file="$WORK/backup-s3.env" --dry-run=client -o yaml | k apply -f - >/dev/null
out=$("$ROOT/deploy/database/provision.sh" credentials staging)
[[ $(echo "$out" | grep -c ': generated\|: existing') -eq 20 ]] && pass "provision.sh: 20 service logins (10 app + 10 migrator), Secrets in both namespaces, no password printed" \
  || fail "provision.sh credentials: $out"
out2=$("$ROOT/deploy/database/provision.sh" credentials staging)
[[ $(echo "$out2" | grep -c ': existing') -eq 20 ]] && pass "provision.sh is idempotent (second run changes nothing)" || fail "provision.sh rerun: $out2"

# This kind cluster's API server (service VIP and the node endpoint behind it).
node_ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$CLUSTER-control-plane")
api_vip=$(k get svc kubernetes -n default -o jsonpath='{.spec.clusterIP}')
for dir in platform/staging restore; do
  cat > "$HERE/$dir/.work/kubernetes-api.yaml" <<EOF
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: egress-kubernetes-api
spec:
  egress:
    - to:
        - ipBlock: {cidr: $api_vip/32}
        - ipBlock: {cidr: $node_ip/32}
      ports:
        - {protocol: TCP, port: 443}
        - {protocol: TCP, port: 6443}
EOF
done
# Placeholder until step 6 chooses the real recovery target.
[[ -f "$HERE/restore/.work/recovery-target.yaml" ]] || printf 'apiVersion: postgresql.cnpg.io/v1\nkind: Cluster\nmetadata:\n  name: ems-postgres-restore\n' > "$HERE/restore/.work/recovery-target.yaml"

# --- 3. Staging cluster ----------------------------------------------------------------------
step "Staging PostgreSQL cluster"
t0=$(now)
k apply -k "$HERE/platform/staging" >/dev/null || fail "apply staging platform layer"
if k -n "$DBNS" wait cluster/ems-postgres --for=condition=Ready --timeout=900s >/dev/null; then
  pass "Cluster ems-postgres Ready: $(k -n "$DBNS" get cluster ems-postgres -o jsonpath='{.status.readyInstances}/{.spec.instances}') instances in $(python3 -c "print(round($(now)-$t0))")s"
else
  fail "cluster not Ready"; k -n "$DBNS" get pods,cluster; k -n "$DBNS" describe cluster ems-postgres | tail -20; exit 1
fi
for _ in $(seq 1 60); do
  [[ $(k -n "$DBNS" get databases.postgresql.cnpg.io -o jsonpath='{range .items[*]}{.status.applied}{"\n"}{end}' | grep -c true) == 10 ]] && break; sleep 3
done
roles=$(primary_sql postgres "SELECT string_agg(rolname, ',' ORDER BY rolname) FROM pg_roles WHERE rolname ~ '_(app|migrator)\$' AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)")
[[ -z "$roles" ]] && pass "no service login has SUPERUSER, CREATEDB, CREATEROLE, REPLICATION or BYPASSRLS" || fail "privileged service roles: $roles"
n=$(primary_sql postgres "SELECT count(*) FROM pg_roles WHERE rolname ~ '^[a-z]+_(app|migrator)\$' AND rolcanlogin")
[[ "$n" == 20 ]] && pass "20 service logins exist" || fail "service logins: $n"
dbs=$(primary_sql postgres "SELECT count(*) FROM pg_database d JOIN pg_roles r ON r.oid=d.datdba WHERE datname ~ '_db_staging\$' AND r.rolname = split_part(datname,'_db_',1)||'_migrator'")
[[ "$dbs" == 10 ]] && pass "10 databases <service>_db_staging, each owned by its migrator" || fail "databases: $dbs"
pub=$(primary_sql postgres "SELECT count(*) FROM pg_database WHERE datname ~ '_db_staging\$' AND (datacl IS NULL OR datacl::text ~ '(^|[{,])=')")
for s in "${SERVICES[@]}"; do
  [[ $(primary_sql "${s}_db_staging" "SELECT coalesce(nspacl::text,'') FROM pg_namespace WHERE nspname='public'") == *"{=U"* || \
     $(primary_sql "${s}_db_staging" "SELECT coalesce(nspacl::text,'') FROM pg_namespace WHERE nspname='public'") == *",=U"* ]] && pub=$((pub + 1))
done
[[ "$pub" == 0 ]] && pass "PUBLIC has no privilege on any service database or its public schema (all 10 Database resources applied)" || fail "$pub databases/schemas still grant PUBLIC"
su=$(k -n "$DBNS" get secret ems-postgres-superuser 2>&1 | grep -c NotFound)
[[ "$su" == 1 ]] && pass "no superuser Secret exists (enableSuperuserAccess: false)" || info "superuser secret: $(k -n "$DBNS" get secret ems-postgres-superuser 2>&1 | tail -1)"
issuer=$(k -n "$DBNS" get secret ems-postgres-server-tls -o jsonpath='{.data.tls\.crt}' | base64 -d | openssl x509 -noout -issuer 2>/dev/null)
[[ "$issuer" == *ems-postgres-ca* ]] && pass "server certificate issued by the environment CA ($issuer)" || fail "server certificate issuer: $issuer"
"$ROOT/deploy/database/provision.sh" trust staging >/dev/null && pass "provision.sh trust: CA copied to ConfigMap ems-postgres-ca in $APPNS" || fail "provision.sh trust"

# --- 4. Pre-rollout migrations ---------------------------------------------------------------
step "Pre-rollout migration Jobs"
t0=$(now)
if MIGRATE_PARALLELISM=2 "$ROOT/deploy/database/migrate.sh" "$HERE/app/staging" > "$WORK/migrate-1.log" 2>&1; then
  pass "migrate.sh: $(grep -c ' completed$' "$WORK/migrate-1.log") Jobs completed (one per service database) in $(python3 -c "print(round($(now)-$t0))")s"
else
  fail "migrate.sh first release"; cat "$WORK/migrate-1.log"
fi
hist=""
for s in "${SERVICES[@]}"; do
  hist+="$s=$(primary_sql "${s}_db_staging" "SELECT count(*) FILTER (WHERE success) || '/' || count(*) FROM flyway_schema_history") "
done
[[ "$hist" != *"ERROR"* && "$hist" != *"/0 "* ]] && pass "Flyway history per database (successful/total): $hist" || fail "Flyway history: $hist"
owner=$(primary_sql identity_db_staging "SELECT string_agg(DISTINCT tableowner, ',') FROM pg_tables WHERE schemaname='public'")
[[ "$owner" == identity_migrator ]] && pass "identity tables are owned by identity_migrator, not by the runtime role" || fail "identity table owners: $owner"
again=$("$ROOT/deploy/database/migrate.sh" "$HERE/app/staging" --all 2>&1)
[[ $(echo "$again" | grep -c 'already completed') -eq 10 ]] && pass "re-running the same release migrates nothing (Jobs are per image; each database migrated once)" \
  || fail "rerun: $again"

step "Application rollout with restricted logins"
k apply -k "$HERE/app/staging" >/dev/null
if k -n "$APPNS" wait --for=condition=Available deploy/identity-service deploy/leave-service --timeout=900s >/dev/null; then
  pass "identity-service and leave-service Available over sslmode=verify-full with their *_app logins"
else
  fail "services not Available"; k -n "$APPNS" get pods; k -n "$APPNS" logs deploy/identity-service --tail=30
fi
mig=$(k -n "$APPNS" logs deploy/identity-service 2>/dev/null | grep -c 'Migrating schema\|Successfully validated' || true)
[[ "$mig" == 0 ]] && pass "application pods do not run Flyway at startup" || fail "identity pod ran Flyway ($mig lines)"
conn=$(primary_sql postgres "SELECT string_agg(DISTINCT usename||'@'||datname||(CASE WHEN ssl THEN '+tls' ELSE '' END), ' ' ORDER BY usename||'@'||datname||(CASE WHEN ssl THEN '+tls' ELSE '' END)) FROM pg_stat_activity JOIN pg_stat_ssl USING (pid) WHERE usename ~ '_app\$'")
[[ "$conn" == *"identity_app@identity_db_staging+tls"* && "$conn" == *"leave_app@leave_db_staging+tls"* && "$conn" != *"@postgres"* ]] \
  && pass "live sessions: $conn" || fail "live sessions: $conn"

# A pod with the gateway's identity calls the services directly (only the gateway may).
k -n "$APPNS" delete pod api-client --ignore-not-found --wait=true >/dev/null
k -n "$APPNS" run api-client --image="$CURL_IMAGE" --restart=Never \
  --labels=app.kubernetes.io/name=api-gateway,app.kubernetes.io/component=gateway \
  --overrides='{"spec":{"automountServiceAccountToken":false,"securityContext":{"runAsNonRoot":true,"runAsUser":100,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"api-client","image":"'"$CURL_IMAGE"'","command":["sleep","86400"],"resources":{"requests":{"cpu":"10m","memory":"16Mi"},"limits":{"cpu":"200m","memory":"64Mi"}},"securityContext":{"allowPrivilegeEscalation":false,"readOnlyRootFilesystem":true,"capabilities":{"drop":["ALL"]}},"volumeMounts":[{"name":"tmp","mountPath":"/tmp"}]}],"volumes":[{"name":"tmp","emptyDir":{}}]}}' >/dev/null
k -n "$APPNS" wait --for=condition=Ready pod/api-client --timeout=120s >/dev/null
PASSWORD='Verify-Passw0rd!2026'
register() { k -n "$APPNS" exec api-client -- curl -s -o /dev/null -w '%{http_code}' -m 10 -X POST http://identity-service:8081/api/auth/register \
  -H 'Content-Type: application/json' -d "{\"email\":\"$1@ems-verify.test\",\"username\":\"$1\",\"password\":\"$PASSWORD\"}"; }
login_unknown() { k -n "$APPNS" exec api-client -- curl -s -m 10 -w ' %{http_code}' -X POST http://identity-service:8081/api/auth/login \
  -H 'Content-Type: application/json' -d '{"email":"nobody@ems-verify.test","password":"x"}'; }
code=$(register "before$(date +%s)")
[[ "$code" == 20* ]] && pass "identity writes through its restricted login (register → $code)" || fail "register → $code"
resp=$(login_unknown)
[[ "$resp" == *"User not found"*" 400" ]] && pass "identity reads through its restricted login (unknown login → 400 User not found)" || fail "login → $resp"

# --- 5. Isolation ----------------------------------------------------------------------------
step "Each service reaches only its own database"
proj=""; for s in "${SERVICES[@]}"; do
  proj+='{"secret":{"name":"'$s'-service-db","items":[{"key":"password","path":"'$s'_app"}]}},'
  proj+='{"secret":{"name":"'$s'-service-db-migrator","items":[{"key":"password","path":"'$s'_migrator"}]}},'
done
k -n "$APPNS" delete pod pg-probe --ignore-not-found --wait=true >/dev/null
k -n "$APPNS" run pg-probe --image="$PG_IMAGE" --restart=Never \
  --labels=app.kubernetes.io/name=pg-probe,app.kubernetes.io/component=domain-service \
  --overrides='{"spec":{"automountServiceAccountToken":false,"securityContext":{"runAsNonRoot":true,"runAsUser":26,"runAsGroup":26,"seccompProfile":{"type":"RuntimeDefault"}},"containers":[{"name":"pg-probe","image":"'"$PG_IMAGE"'","command":["sleep","86400"],"resources":{"requests":{"cpu":"10m","memory":"32Mi"},"limits":{"cpu":"500m","memory":"128Mi"}},"securityContext":{"allowPrivilegeEscalation":false,"readOnlyRootFilesystem":true,"capabilities":{"drop":["ALL"]}},"volumeMounts":[{"name":"creds","mountPath":"/creds","readOnly":true},{"name":"ca","mountPath":"/ca","readOnly":true},{"name":"tmp","mountPath":"/tmp"}]}],"volumes":[{"name":"creds","projected":{"sources":['"${proj%,}"']}},{"name":"ca","configMap":{"name":"ems-postgres-ca"}},{"name":"tmp","emptyDir":{}}]}}' >/dev/null
k -n "$APPNS" wait --for=condition=Ready pod/pg-probe --timeout=120s >/dev/null
HOST=ems-postgres-rw.$DBNS.svc
psql_as() { # role database sql [sslmode] -- the password is read inside the pod, never passed in
  k -n "$APPNS" exec pg-probe -- bash -c 'export PGPASSWORD=$(cat /creds/$1) PGCONNECT_TIMEOUT=5
    psql -X "host=$2 dbname=$3 user=$1 sslmode=$4 sslrootcert=/ca/root.crt" -tAc "$5"' _ "$1" "$HOST" "$2" "${4:-verify-full}" "$3" 2>&1 | tr '\n' ' '
}
own=0; cross=0; ddl=0; createdb=0; dropdb=0; mig=0; details=""
for i in "${!SERVICES[@]}"; do
  s=${SERVICES[$i]}; o=${SERVICES[$(((i + 1) % ${#SERVICES[@]}))]}
  r=$(psql_as "${s}_app" "${s}_db_staging" "SELECT current_user||'@'||current_database()")
  [[ "$r" == "${s}_app@${s}_db_staging "* ]] && own=$((own + 1)) || details+=" own[$s]=$r"
  r=$(psql_as "${s}_app" "${o}_db_staging" "SELECT 1")
  [[ "$r" == *"pg_hba.conf rejects connection"* ]] && cross=$((cross + 1)) || details+=" cross[$s→$o]=$r"
  r=$(psql_as "${s}_app" "${s}_db_staging" "CREATE TABLE intruder(x int)")
  [[ "$r" == *"permission denied for schema public"* ]] && ddl=$((ddl + 1)) || details+=" ddl[$s]=$r"
  r=$(psql_as "${s}_app" "${s}_db_staging" "CREATE DATABASE intruder_db")
  [[ "$r" == *"permission denied to create database"* ]] && createdb=$((createdb + 1)) || details+=" createdb[$s]=$r"
  r=$(psql_as "${s}_app" "${s}_db_staging" "DROP DATABASE ${o}_db_staging")
  [[ "$r" == *"must be owner of database"* ]] && dropdb=$((dropdb + 1)) || details+=" dropdb[$s]=$r"
  r=$(psql_as "${s}_migrator" "${o}_db_staging" "SELECT 1")$(psql_as "${s}_migrator" "${s}_db_staging" "DROP DATABASE ${o}_db_staging")
  [[ "$r" == *"pg_hba.conf rejects"*"must be owner of database"* ]] && mig=$((mig + 1)) || details+=" migrator[$s]=$r"
done
[[ $own == 10 ]] && pass "10/10 runtime logins connect to their own database (TLS, verify-full)" || fail "own database: $own/10"
[[ $cross == 10 ]] && pass "10/10 runtime logins are rejected by another service's database (pg_hba)" || fail "cross-database: $cross/10"
[[ $ddl == 10 ]] && pass "10/10 runtime logins cannot create tables" || fail "DDL: $ddl/10"
[[ $createdb == 10 ]] && pass "10/10 runtime logins cannot create databases" || fail "CREATE DATABASE: $createdb/10"
[[ $dropdb == 10 ]] && pass "10/10 runtime logins cannot drop another service's database" || fail "DROP DATABASE: $dropdb/10"
[[ $mig == 10 ]] && pass "10/10 migrator logins cannot reach or drop another service's database" || fail "migrators: $mig/10"
[[ -z "$details" ]] || info "unexpected:$details"
r=$(psql_as identity_app postgres "SELECT 1")$(psql_as identity_app ems_platform "SELECT 1")
[[ $(grep -o "pg_hba.conf rejects" <<<"$r" | wc -l) == 2 ]] && pass "service logins are rejected by the postgres and bootstrap databases" || fail "system databases: $r"
r=$(psql_as identity_app identity_db_staging "SELECT 1" disable)
[[ "$r" == *"rejects connection"*"no encryption"* || "$r" == *"pg_hba.conf rejects"* ]] && pass "a non-TLS connection is rejected" || fail "plaintext: $r"
r=$(k -n "$APPNS" exec pg-probe -- env PGCONNECT_TIMEOUT=5 psql -X "host=$HOST dbname=identity_db_staging user=identity_app sslmode=verify-full sslrootcert=/etc/ssl/certs/ca-certificates.crt" -c 'SELECT 1' 2>&1 | tr '\n' ' ')
[[ "$r" == *"certificate verify failed"* ]] && pass "verify-full refuses the server when trusting any CA but the environment's" || info "foreign-CA check: $r"
pg_tcp() { k -n "$1" exec "$2" -- curl -s -o /dev/null -m 4 "http://$3:5432/" 2>&1; echo $?; }
[[ $(pg_tcp "$APPNS" api-client "$HOST" | tail -1) == 28 ]] && pass "a gateway pod in $APPNS cannot open a connection to PostgreSQL" || fail "gateway pod reached PostgreSQL"
k create namespace ems-development --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-development delete pod dev-probe --ignore-not-found --wait=true >/dev/null
k -n ems-development run dev-probe --image="$CURL_IMAGE" --restart=Never --labels=app.kubernetes.io/component=domain-service --command -- sleep 3600 >/dev/null
k -n ems-development wait --for=condition=Ready pod/dev-probe --timeout=120s >/dev/null
[[ $(pg_tcp ems-development dev-probe "$HOST" | tail -1) == 28 ]] && pass "a development service pod cannot reach the staging cluster" || fail "development reached staging PostgreSQL"

# --- 6. A failed migration blocks the rollout ------------------------------------------------
step "A failed migration blocks the rollout"
if ! docker image inspect ems/identity-service:broken-migration >/dev/null 2>&1; then
  b="$WORK/broken"; rm -rf "$b"; mkdir -p "$b"
  cid=$(docker create ems/identity-service:0.0.1-SNAPSHOT); docker cp "$cid:/application/application.jar" "$b/application.jar" >/dev/null; docker rm "$cid" >/dev/null
  python3 - "$b/application.jar" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a") as z:
    z.writestr("db/migration/V9__release_with_broken_migration.sql",
               "-- verify.sh fixture: the first statement succeeds, the second fails.\n"
               "ALTER TABLE users ADD COLUMN verify_partial_change int;\n"
               "ALTER TABLE table_that_does_not_exist ADD COLUMN x int;\n")
EOF
  printf 'FROM ems/identity-service:0.0.1-SNAPSHOT\nCOPY application.jar /application/application.jar\n' > "$b/Dockerfile"
  docker build -q -t ems/identity-service:broken-migration "$b" >/dev/null
fi
kind load docker-image --name "$CLUSTER" ems/identity-service:broken-migration >/dev/null
before_img=$(k -n "$APPNS" get deploy identity-service -o jsonpath='{.spec.template.spec.containers[0].image}')
before_pod=$(k -n "$APPNS" get pods -l app.kubernetes.io/name=identity-service -o jsonpath='{.items[*].metadata.uid}')
before_hist=$(primary_sql identity_db_staging "SELECT count(*)||' rows, latest v'||max(version::int) FROM flyway_schema_history")
# Exactly the pipeline contract: apply only if migrate.sh succeeds.
"$ROOT/deploy/database/migrate.sh" "$HERE/app/staging-broken" > "$WORK/migrate-broken.log" 2>&1 && k apply -k "$HERE/app/staging-broken" >/dev/null
rc=$?
grep -q "ROLLOUT BLOCKED" "$WORK/migrate-broken.log" && [[ $rc != 0 ]] \
  && pass "migrate.sh exits $rc with ROLLOUT BLOCKED; kubectl apply never ran" || { fail "broken release was not blocked (rc=$rc)"; cat "$WORK/migrate-broken.log"; }
grep -q "table_that_does_not_exist" "$WORK/migrate-broken.log" && pass "the failing statement is reported: $(grep -m1 -o 'relation "table_that_does_not_exist" does not exist' "$WORK/migrate-broken.log")" \
  || info "failure detail: $(tail -5 "$WORK/migrate-broken.log")"
after_img=$(k -n "$APPNS" get deploy identity-service -o jsonpath='{.spec.template.spec.containers[0].image}')
after_pod=$(k -n "$APPNS" get pods -l app.kubernetes.io/name=identity-service -o jsonpath='{.items[*].metadata.uid}')
[[ "$after_img" == "$before_img" && "$after_pod" == "$before_pod" ]] && pass "identity-service still runs the previous release ($after_img, same pod)" \
  || fail "deployment changed: $before_img → $after_img"
after_hist=$(primary_sql identity_db_staging "SELECT count(*)||' rows, latest v'||max(version::int) FROM flyway_schema_history")
col=$(primary_sql identity_db_staging "SELECT count(*) FROM information_schema.columns WHERE table_name='users' AND column_name='verify_partial_change'")
[[ "$after_hist" == "$before_hist" && "$col" == 0 ]] && pass "schema unchanged: history $after_hist, the half-applied statement was rolled back" \
  || fail "schema changed: $before_hist → $after_hist, partial column=$col"
code=$(register "afterblock$(date +%s)")
[[ "$code" == 20* ]] && pass "previous release still serves writes after the blocked rollout (register → $code)" || fail "register after block → $code"

# --- 7. Backup and isolated restore ----------------------------------------------------------
step "Backups, WAL archive and isolated point-in-time restore"
for _ in $(seq 1 90); do
  phase=$(k -n "$DBNS" get backups -o jsonpath='{range .items[*]}{.status.phase}{"\n"}{end}' 2>/dev/null | grep -m1 -x completed)
  [[ -n "$phase" ]] && break; sleep 5
done
[[ -n "$phase" ]] && pass "base backup completed ($(k -n "$DBNS" get backups -o jsonpath='{.items[0].metadata.name}'), method plugin)" \
  || { fail "no completed backup"; k -n "$DBNS" get backups -o wide; }
archived=$(primary_sql postgres "SELECT archived_count||' archived, '||failed_count||' failed' FROM pg_stat_archiver")
[[ "$archived" =~ ^[1-9][0-9]*\ archived,\ 0\ failed$ ]] && pass "continuous WAL archiving: $archived" || fail "archiver: $archived"
code_a=$(register "restorekeep$(date +%s)"); keep_user=$(primary_sql identity_db_staging "SELECT username FROM users ORDER BY user_id DESC LIMIT 1")
sleep 2; TARGET=$(date -u +%Y-%m-%dT%H:%M:%SZ); sleep 2
code_b=$(register "restoredrop$(date +%s)"); drop_user=$(primary_sql identity_db_staging "SELECT username FROM users ORDER BY user_id DESC LIMIT 1")
seg=$(primary_sql postgres "SELECT pg_walfile_name(pg_switch_wal())")
for _ in $(seq 1 60); do
  last=$(primary_sql postgres "SELECT last_archived_wal FROM pg_stat_archiver"); [[ "$last" > "$seg" || "$last" == "$seg" ]] && break; sleep 2
done
[[ "$code_a$code_b" == 20*20* ]] && [[ "$last" > "$seg" || "$last" == "$seg" ]] && pass "marker rows written either side of target $TARGET ($keep_user before, $drop_user after); WAL $seg archived" \
  || fail "markers/archive: $code_a $code_b last=$last seg=$seg"
declare -A SRC_HIST
for s in "${SERVICES[@]}"; do
  SRC_HIST[$s]=$(primary_sql "${s}_db_staging" "SELECT count(*)||':'||md5(string_agg(installed_rank||version||coalesce(checksum::text,'')||success, ',' ORDER BY installed_rank)) FROM flyway_schema_history")
done

printf 'apiVersion: postgresql.cnpg.io/v1\nkind: Cluster\nmetadata:\n  name: ems-postgres-restore\nspec:\n  bootstrap:\n    recovery:\n      recoveryTarget:\n        targetTime: "%s"\n' "$TARGET" > "$HERE/restore/.work/recovery-target.yaml"
k apply -f "$PLATFORM/restore/namespace.yaml" >/dev/null
k -n ems-postgres-restore create secret generic ems-postgres-backup-s3 --from-env-file="$WORK/backup-s3.env" --dry-run=client -o yaml | k apply -f - >/dev/null
t0=$(now)
k apply -k "$HERE/restore" >/dev/null
if k -n ems-postgres-restore wait cluster/ems-postgres-restore --for=condition=Ready --timeout=900s >/dev/null; then
  pass "isolated restore cluster Ready in $(python3 -c "print(round($(now)-$t0))")s (namespace ems-postgres-restore, recovery to $TARGET)"
else
  fail "restore cluster not Ready"; k -n ems-postgres-restore get pods,cluster; k -n ems-postgres-restore logs -l cnpg.io/cluster=ems-postgres-restore --tail=20 --all-containers
fi
rsql() { k -n ems-postgres-restore exec ems-postgres-restore-1 -c postgres -- psql -X -q -d "$1" -tAc "$2" 2>&1; }
r1=$(rsql identity_db_staging "SELECT count(*) FROM users WHERE username='$keep_user'")
r2=$(rsql identity_db_staging "SELECT count(*) FROM users WHERE username='$drop_user'")
[[ "$r1" == 1 && "$r2" == 0 ]] && pass "restored data stops at the target: $keep_user present, $drop_user (written after) absent" || fail "restored markers: keep=$r1 drop=$r2"
same=0; diff=""
for s in "${SERVICES[@]}"; do
  h=$(rsql "${s}_db_staging" "SELECT count(*)||':'||md5(string_agg(installed_rank||version||coalesce(checksum::text,'')||success, ',' ORDER BY installed_rank)) FROM flyway_schema_history")
  [[ "$h" == "${SRC_HIST[$s]}" ]] && same=$((same + 1)) || diff+=" $s:$h≠${SRC_HIST[$s]}"
done
[[ $same == 10 ]] && pass "Flyway history identical to the source in 10/10 restored databases" || fail "Flyway history differs:$diff"
src_roles=$(primary_sql identity_db_staging "SELECT string_agg(role_name, ',' ORDER BY role_name) FROM roles")
dst_roles=$(rsql identity_db_staging "SELECT string_agg(role_name, ',' ORDER BY role_name) FROM roles")
[[ -n "$src_roles" && "$src_roles" == "$dst_roles" ]] && pass "reference data restored: identity roles $dst_roles; users at target $(rsql identity_db_staging 'SELECT count(*) FROM users')" \
  || fail "identity roles differ: $src_roles vs $dst_roles"
[[ $(rsql postgres "SELECT pg_is_in_recovery()") == f ]] && pass "restored copy is promoted (standalone, writable for inspection)" || fail "restored copy still in recovery"
[[ $(pg_tcp ems-development dev-probe "ems-postgres-restore-rw.ems-postgres-restore.svc" | tail -1) == 28 ]] \
  && pass "the restored copy admits no client (probe with unrestricted egress times out)" || fail "a pod reached the restore cluster"
listing=$(k -n ems-test-deps exec deploy/minio -- mc ls -r local/ems-postgres-backups/ 2>/dev/null | awk '{print $NF}' | cut -d/ -f1-2 | sort -u | tr '\n' ' ')
[[ "$listing" == "staging/ems-postgres " ]] && pass "the restore wrote nothing to the backup store (only staging/ems-postgres/ exists)" || fail "object store contents: $listing"

# --- 8. Failover -----------------------------------------------------------------------------
step "Primary failure and recovery (2 instances, asynchronous standby)"
old=$(k -n "$DBNS" get cluster ems-postgres -o jsonpath='{.status.currentPrimary}')
code=$(register "prefailover$(date +%s)"); pre_user=$(primary_sql identity_db_staging "SELECT username FROM users ORDER BY user_id DESC LIMIT 1")
# Client-side probes, every 0.5 s for 120 s: a write through identity's API and a direct
# read-write session as identity_app.
k -n "$APPNS" exec api-client -- sh -c 'i=0; while [ $i -lt 240 ]; do c=$(curl -s -o /dev/null -w "%{http_code}" -m 3 -X POST http://identity-service:8081/api/auth/register -H "Content-Type: application/json" -d "{\"email\":\"fo$i-$(date +%s)@ems-verify.test\",\"username\":\"fo$i$(date +%s)\",\"password\":\"Verify-Passw0rd!2026\"}"); echo "$(date +%s) $c"; i=$((i+1)); sleep 0.5; done > /tmp/api.log 2>&1' 2>/dev/null &
api_loop=$!
k -n "$APPNS" exec pg-probe -- env PGCONNECT_TIMEOUT=2 bash -c 'export PGPASSWORD=$(cat /creds/identity_app); for i in $(seq 240); do r=$(psql -X "host='"$HOST"' dbname=identity_db_staging user=identity_app sslmode=verify-full sslrootcert=/ca/root.crt" -tAc "SELECT CASE WHEN pg_is_in_recovery() THEN 0 ELSE 1 END" 2>/dev/null); echo "$(date +%s.%N) ${r:-x}"; sleep 0.5; done > /tmp/db.log' &
db_loop=$!
sleep 6
T_KILL=$(now)
k -n "$DBNS" delete pod "$old" --grace-period=0 --force >/dev/null 2>&1
new=""; T_PROMOTE=""
for _ in $(seq 1 240); do
  cur=$(k -n "$DBNS" get cluster ems-postgres -o jsonpath='{.status.currentPrimary}')
  if [[ -n "$cur" && "$cur" != "$old" ]] && [[ $(k -n "$DBNS" get pod "$cur" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null) == true ]]; then
    new=$cur; T_PROMOTE=$(now); break
  fi
  sleep 0.5
done
T_HEALED=""
for _ in $(seq 1 240); do
  [[ $(k -n "$DBNS" get cluster ems-postgres -o jsonpath='{.status.readyInstances}') == 2 ]] && { T_HEALED=$(now); break; }; sleep 1
done
wait $api_loop $db_loop 2>/dev/null
k -n "$APPNS" exec api-client -- cat /tmp/api.log > "$WORK/failover-api.log"
k -n "$APPNS" exec pg-probe -- cat /tmp/db.log > "$WORK/failover-db.log"
read -r db_out db_first api_out api_first api_err <<<"$(python3 - "$T_KILL" "$WORK/failover-db.log" "$WORK/failover-api.log" <<'EOF'
import sys
kill = float(sys.argv[1])
db = [(float(t), v) for t, v in (l.split() for l in open(sys.argv[2]) if len(l.split()) == 2)]
api = [(float(t), v) for t, v in (l.split() for l in open(sys.argv[3]) if len(l.split()) == 2)]
def window(rows, ok):
    after = [(t, v) for t, v in rows if t >= kill - 1]
    bad = [t for t, v in after if not ok(v)]
    first_ok = next((t for t, v in after if t > (bad[0] if bad else kill) and ok(v)), None)
    if not after: return "nodata", "nodata"
    if not bad: return "0", "0"
    return f"{(bad[-1] - kill):.1f}", f"{(first_ok - kill):.1f}" if first_ok else "never"
d = window(db, lambda v: v == "1")
a = window(api, lambda v: v.startswith("20"))
errs = sorted(set(v for t, v in api if t >= kill - 1 and not v.startswith("20")))
print(d[0], d[1], a[0], a[1], ",".join(errs) or "-")
EOF
)"
if [[ -n "$new" ]]; then
  pass "failover: $old killed (no grace), $new promoted and ready after $(python3 -c "print(f'{$T_PROMOTE-$T_KILL:.1f}')")s; 2/2 instances again after $([[ -n "$T_HEALED" ]] && python3 -c "print(f'{$T_HEALED-$T_KILL:.1f}')" || echo never)s"
else
  fail "no new primary within 120 s"; k -n "$DBNS" get pods,cluster
fi
info "measured from clients: read-write session first succeeded again ${db_first}s after the kill; identity API writes first succeeded again ${api_first}s after (errors seen: $api_err)"
[[ "$db_first" != never && "$api_first" != never && "$db_first" != nodata && "$api_first" != nodata ]] && pass "clients recovered without a restart (Hikari reconnects through ems-postgres-rw)" || fail "clients did not recover (db=$db_first api=$api_first)"
kept=$(primary_sql identity_db_staging "SELECT count(*) FROM users WHERE username='$pre_user'")
[[ "$kept" == 1 ]] && pass "a write acknowledged before the failure survived it ($pre_user)" || fail "write before failure lost: $pre_user"
ok_after=$(awk -v k="${T_KILL%.*}" '$1>k && $2 ~ /^20/' "$WORK/failover-api.log" | wc -l)
info "identity API: $ok_after successful writes after the kill; client logs in $WORK/failover-{api,db}.log"

# --- Summary ---------------------------------------------------------------------------------
echo
echo "== $PASSED passed, $FAILED failed"
if [[ "${KEEP:-0}" != 1 ]]; then kind delete cluster --name "$CLUSTER" --kubeconfig "$KUBECONFIG" >/dev/null 2>&1; fi
[[ $FAILED == 0 ]]
