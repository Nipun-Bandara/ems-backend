#!/usr/bin/env bash
# End-to-end check of the RabbitMQ platform (docs/rabbitmq.md#verification) in a disposable kind
# cluster named ems-rabbitmq. Never touches any other cluster or context.
#
#   deploy/platform/rabbitmq/verify/verify.sh        # KEEP=1 leaves the cluster running
#
# Needs docker, kind >= 0.24, kubectl, openssl, python3 + PyYAML, JDK 21 (javac, jar), the AMQP
# client jar in the local Maven repository, the ems/identity-service and ems/notification-service
# images (deploy/k8s/verify/verify.sh builds them), and network access for the pinned operator
# manifests and images.
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
PLATFORM="$ROOT/deploy/platform/rabbitmq"
CLUSTER=ems-rabbitmq
CTX=kind-$CLUSTER
WORK="$HERE/.work"
MQ=ems-staging-rabbitmq
DEVMQ=ems-development-rabbitmq
APPNS=ems-staging
DEVNS=ems-development
HOST=ems-rabbitmq.$MQ.svc
DEVHOST=ems-rabbitmq.$DEVMQ.svc
CLIENT_IMAGE=ems/notification-service:0.0.1-SNAPSHOT
CURL_IMAGE=curlimages/curl:8.11.1
AMQP_JAR=${AMQP_CLIENT_JAR:-$HOME/.m2/repository/com/rabbitmq/amqp-client/5.27.1/amqp-client-5.27.1.jar}
mkdir -p "$WORK" "$HERE/app/staging/.work"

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
secs() { python3 -c "print(f'{$2 - $1:.1f}')"; }

# rabbitmqctl on a running node of an environment's broker.
mqctl() { # namespace args...
  local ns=$1; shift
  local pod
  pod=$(k -n "$ns" get pods -l app.kubernetes.io/name=ems-rabbitmq \
    -o jsonpath='{range .items[?(@.status.containerStatuses[0].ready==true)]}{.metadata.name}{"\n"}{end}' | head -1)
  k -n "$ns" exec "$pod" -c rabbitmq -- "$@" 2>/dev/null
}
queue_field() { # namespace queue field -> value from list_queues
  mqctl "$1" rabbitmqctl list_queues -p ems-staging name "$3" --formatter json -q \
    | python3 -c "import json,sys; print(next((str(q['$3']) for q in json.load(sys.stdin) if q['name']=='$2'), 'missing'))"
}
wait_queue() { # namespace queue messages timeout
  local i
  for i in $(seq 1 "$4"); do [[ $(queue_field "$1" "$2" messages) == "$3" ]] && return 0; sleep 1; done
  return 1
}

POD_SPEC_SECURITY='"automountServiceAccountToken":false,"securityContext":{"runAsNonRoot":true,"seccompProfile":{"type":"RuntimeDefault"}}'
# A long-running curl pod for reachability checks: curl exits 28 when a NetworkPolicy drops the
# connection, and something else (handshake/protocol errors, HTTP codes) when it is reachable.
curl_pod() { # namespace name labels
  k -n "$1" delete pod "$2" --ignore-not-found --wait=true >/dev/null 2>&1
  k -n "$1" run "$2" --image="$CURL_IMAGE" --restart=Never --labels="$3" \
    --overrides='{"spec":{'"$POD_SPEC_SECURITY"',"containers":[{"name":"'"$2"'","image":"'"$CURL_IMAGE"'","command":["sleep","86400"],"resources":{"requests":{"cpu":"10m","memory":"16Mi"},"limits":{"cpu":"200m","memory":"64Mi"}},"securityContext":{"runAsUser":100,"allowPrivilegeEscalation":false,"readOnlyRootFilesystem":true,"capabilities":{"drop":["ALL"]}},"volumeMounts":[{"name":"tmp","mountPath":"/tmp"}]}],"volumes":[{"name":"tmp","emptyDir":{}}]}}' >/dev/null
  k -n "$1" wait --for=condition=Ready "pod/$2" --timeout=120s >/dev/null
}
reach() { # namespace pod url -> curl exit code
  k -n "$1" exec "$2" -- curl -sk -o /dev/null --connect-timeout 5 -m 8 "$3" >/dev/null 2>&1; echo $?
}

# The AMQP probe (Probe.java) as a one-off pod, like a service: AMQPS, CA-verified, hostname-checked.
probe() { # namespace secret ca(configmap:NAME|secret:NAME) host vhost labels args...
  local ns=$1 secret=$2 ca=$3 host=$4 vhost=$5 labels=$6; shift 6
  local pod=probe-$(date +%s%N | tail -c 9) cavol args phase i
  if [[ $ca == configmap:* ]]; then cavol="configMap: {name: ${ca#configmap:}, items: [{key: ca.crt, path: ca.crt}]}"
  else cavol="secret: {secretName: ${ca#secret:}, items: [{key: ca.crt, path: ca.crt}]}"; fi
  args=$(python3 -c 'import json,sys; print(json.dumps(sys.argv[1:]))' "$@")
  k -n "$ns" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: $pod
  labels: {app.kubernetes.io/name: verify-probe, $labels}
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext: {runAsNonRoot: true, seccompProfile: {type: RuntimeDefault}}
  containers:
    - name: probe
      image: $CLIENT_IMAGE
      command: ["java", "-cp", "/opt/probe/probe.jar:/application/lib/*", "Probe"]
      args: $args
      env:
        - {name: JAVA_TOOL_OPTIONS, value: "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx96m -Djava.io.tmpdir=/tmp"}
        - {name: AMQP_HOST, value: $host}
        - {name: AMQP_VHOST, value: $vhost}
        - {name: AMQP_CREDENTIALS_DIR, value: /etc/probe/login}
        - {name: AMQP_CA_FILE, value: /etc/probe/ca/ca.crt}
      resources:
        requests: {cpu: 50m, memory: 160Mi}
        limits: {cpu: "1", memory: 256Mi}
      securityContext: {allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: {drop: [ALL]}}
      volumeMounts:
        - {name: jar, mountPath: /opt/probe, readOnly: true}
        - {name: login, mountPath: /etc/probe/login, readOnly: true}
        - {name: ca, mountPath: /etc/probe/ca, readOnly: true}
        - {name: tmp, mountPath: /tmp}
  volumes:
    - {name: jar, configMap: {name: verify-probe}}
    - {name: login, secret: {secretName: $secret}}
    - {name: ca, $cavol}
    - {name: tmp, emptyDir: {}}
YAML
  for i in $(seq 1 120); do
    phase=$(k -n "$ns" get pod "$pod" -o 'jsonpath={.status.phase}' 2>/dev/null)
    [[ $phase == Succeeded || $phase == Failed ]] && break
    sleep 1
  done
  k -n "$ns" logs "$pod" 2>&1 | grep -v '^Picked up' | tail -1
  k -n "$ns" delete pod "$pod" --wait=false >/dev/null 2>&1
}
STAGING_APP_PROBE="app.kubernetes.io/component: domain-service"
TOOL_PROBE='ems.io/broker-tool: "true"'

# --- 0. Static checks ------------------------------------------------------------------------
step "Render and validate"
python3 "$PLATFORM/validate.py" && pass "broker overlays: structure (replicas 1/3/3, vhost per environment, one login per service, private ports)" \
  || fail "broker overlays: structure"
python3 "$ROOT/deploy/k8s/overlays/validate.py" >/dev/null && pass "application overlays: structure (item 53 checks still hold)" \
  || fail "application overlays: structure"
# The validator must catch a permission that reaches another service's queue.
rm -rf "$WORK/neg" && mkdir -p "$WORK/neg/staging"
cat > "$WORK/neg/staging/kustomization.yaml" <<'EOF'
resources: [../../../../cluster/overlays/staging]
patches:
  - target: {kind: Permission, name: ems-identity}
    patch: |-
      - op: replace
        path: /spec/permissions/read
        value: '^(ems\.events|ems\.dlx|identity\.(q|retry|parked)|notification\.q)$'
EOF
neg=$(python3 "$PLATFORM/validate.py" "$WORK/neg/staging" 2>&1)
[[ "$neg" == *"another service's queue notification.q"* ]] && pass "validator rejects a login that can read another service's queue" \
  || fail "validator accepted a widened permission: $neg"
python3 - "$PLATFORM/monitoring/prometheusrule.yaml" "$WORK/rules.yml" <<'EOF'
import sys, yaml
yaml.safe_dump({"groups": yaml.safe_load(open(sys.argv[1]))["spec"]["groups"]}, open(sys.argv[2], "w"))
EOF
if out=$(docker run --rm -v "$WORK/rules.yml:/rules.yml:ro" --entrypoint promtool prom/prometheus:v3.17.0 check rules /rules.yml 2>&1); then
  pass "alert rules: promtool $(echo "$out" | grep -o 'SUCCESS: [0-9]* rules found')"
else fail "promtool: $out"; fi
kubectl kustomize "$PLATFORM/monitoring" >/dev/null && pass "monitoring kustomization renders (ServiceMonitors, PrometheusRule)" || fail "monitoring render"
for f in "$PLATFORM"/operator/install.sh "$PLATFORM"/tools/*.sh "$0"; do bash -n "$f" || fail "syntax: $f"; done
rm -rf "$WORK/classes" && mkdir -p "$WORK/classes"
if javac --release 21 -Xlint:all -Werror -d "$WORK/classes" -cp "$AMQP_JAR" "$HERE/Probe.java" "$PLATFORM/tools/BrokerTool.java" 2>"$WORK/javac.log"; then
  jar --create --file "$WORK/probe.jar" -C "$WORK/classes" . && pass "Probe.java and BrokerTool.java compile against amqp-client 5.27.1 (the version the services ship)"
else fail "javac: $(cat "$WORK/javac.log")"; exit 1; fi

# --- 1. Cluster, images, operators -----------------------------------------------------------
step "Cluster and operators"
for img in ems/identity-service:0.0.1-SNAPSHOT "$CLIENT_IMAGE"; do
  docker image inspect "$img" >/dev/null 2>&1 || { echo "missing $img: build it with deploy/k8s/verify/verify.sh first" >&2; exit 2; }
done
kind get clusters 2>/dev/null | grep -qx "$CLUSTER" || kind create cluster --config "$HERE/kind-config.yaml" --kubeconfig "$KUBECONFIG" --wait 120s
kind export kubeconfig --name "$CLUSTER" --kubeconfig "$KUBECONFIG" >/dev/null 2>&1
IMAGES=(rabbitmq:4.3.9-management ghcr.io/rabbitmq/cluster-operator:2.23.3 ghcr.io/rabbitmq/messaging-topology-operator:1.20.6
  quay.io/jetstack/cert-manager-controller:v1.22.0 quay.io/jetstack/cert-manager-webhook:v1.22.0
  quay.io/jetstack/cert-manager-cainjector:v1.22.0 postgres:17 redis:7-alpine mailhog/mailhog:v1.0.1 "$CURL_IMAGE")
for img in "${IMAGES[@]}"; do docker image inspect "$img" >/dev/null 2>&1 || docker pull -q "$img" >/dev/null; done
kind load docker-image --name "$CLUSTER" "${IMAGES[@]}" ems/identity-service:0.0.1-SNAPSHOT "$CLIENT_IMAGE" >/dev/null
digest=$(grep -o 'sha256:[0-9a-f]*' "$PLATFORM/cluster/base/rabbitmqcluster.yaml" | head -1)
docker exec "$CLUSTER-control-plane" crictl images --digests 2>/dev/null | grep -q "${digest:7:13}" \
  && info "RabbitMQ image digest present on the node" || info "RabbitMQ image digest not in the node store; the node pulls it once"

mkdir -p "$WORK/cache"
if "$PLATFORM/operator/install.sh" --cache "$WORK/cache" >"$WORK/install.log" 2>&1; then
  pass "operators installed from checksum-verified manifests (cert-manager v1.22.0, Cluster Operator v2.23.3, Messaging Topology Operator v1.20.6)"
else fail "operator install: $(tail -5 "$WORK/install.log")"; exit 1; fi
cp "$WORK/cache/cluster-operator.yaml" "$WORK/tampered.yaml" && echo "# tampered" >> "$WORK/tampered.yaml"
grep -q "$(sha256sum "$WORK/tampered.yaml" | cut -c1-64)" "$PLATFORM/operator/versions.env" \
  && fail "tamper fixture matched a pinned checksum" || pass "a modified manifest would not match its pinned checksum"
"$PLATFORM/operator/install.sh" --cache "$WORK/cache" >/dev/null 2>&1 && pass "install.sh is re-runnable" || fail "install.sh rerun"
k -n rabbitmq-system get deploy messaging-topology-operator -o jsonpath='{.spec.template.spec.containers[0].env}' | grep -q SSL_CERT_DIR \
  && pass "topology operator carries the environment-CA trust patch" || fail "topology operator trust patch missing"

# --- 2. Credentials, brokers, trust ----------------------------------------------------------
step "Credentials, brokers and trust"
for env in staging development; do
  k apply -f "$ROOT/deploy/k8s/overlays/$env/namespace.yaml" -f "$PLATFORM/cluster/overlays/$env/namespace.yaml" >/dev/null
done
for env in staging development; do
  out=$("$PLATFORM/tools/provision.sh" credentials "$env" 2>&1)
  [[ $(echo "$out" | grep -c ': generated$') -eq 11 && $(echo "$out" | wc -l) -eq 11 ]] \
    && pass "provision.sh credentials $env: 11 logins generated (10 services + ems-replay), nothing else printed" \
    || { [[ $(echo "$out" | grep -c ': existing$') -eq 11 ]] && info "provision.sh $env: logins already existed (kept cluster)" || fail "provision.sh $env: $out"; }
done
out=$("$PLATFORM/tools/provision.sh" credentials staging)
[[ $(echo "$out" | grep -c ': existing$') -eq 11 ]] && pass "provision.sh is idempotent (second run changes nothing)" || fail "provision.sh rerun: $out"
[[ -z $(k -n "$APPNS" get secret replay-rabbitmq --ignore-not-found -o name) ]] && pass "the replay login exists only in the broker namespace" || fail "replay login copied to $APPNS"
a=$(k -n "$MQ" get secret ems-rabbitmq-user-identity -o jsonpath='{.data.password}'); b=$(k -n "$APPNS" get secret identity-rabbitmq -o jsonpath='{.data.password}')
c=$(k -n "$DEVMQ" get secret ems-rabbitmq-user-identity -o jsonpath='{.data.password}')
[[ -n "$a" && "$a" == "$b" && "$a" != "$c" ]] && pass "each login's two copies match; staging and development passwords differ" || fail "credential copies"

step "Server-side dry run of every environment"
# The topology webhooks check that each login's Secret exists, so production gets throwaway
# namespaces and credentials just for its dry run.
k apply -f "$ROOT/deploy/k8s/overlays/production/namespace.yaml" -f "$PLATFORM/cluster/overlays/production/namespace.yaml" >/dev/null
"$PLATFORM/tools/provision.sh" credentials production >/dev/null
for env in development production staging; do
  if out=$(k apply --dry-run=server -k "$PLATFORM/cluster/overlays/$env" 2>&1); then pass "RabbitMQ $env overlay accepted by the API server and the topology webhooks ($(echo "$out" | wc -l) objects)"
  else fail "RabbitMQ $env dry run: $(echo "$out" | grep -i error | head -3)"; fi
done
k delete namespace ems-production ems-production-rabbitmq --wait=false >/dev/null

t0=$(now)
k apply -k "$HERE/platform/staging" >/dev/null && k apply -k "$HERE/platform/development" >/dev/null || fail "apply broker overlays"
for ns in "$MQ" "$DEVMQ"; do
  for _ in $(seq 1 120); do k -n "$ns" get rabbitmqcluster ems-rabbitmq >/dev/null 2>&1 && break; sleep 2; done
done
if k -n "$MQ" wait --for=condition=AllReplicasReady rabbitmqcluster/ems-rabbitmq --timeout=900s >/dev/null \
  && k -n "$DEVMQ" wait --for=condition=AllReplicasReady rabbitmqcluster/ems-rabbitmq --timeout=600s >/dev/null; then
  pass "staging (3 nodes) and development (1 node) brokers ready in $(secs "$t0" "$(now)")s under default-deny NetworkPolicy and restricted Pod Security"
else fail "brokers not ready"; k -n "$MQ" get pods; k -n "$MQ" describe rabbitmqcluster ems-rabbitmq | tail -20; fi
sleep 5
before=$(k -n "$MQ" get vhosts.rabbitmq.com ems-vhost -o jsonpath='{.status.conditions[0].status} {.status.conditions[0].message}' 2>/dev/null)
info "staging Vhost before the CA is trusted: ${before:0:160}"
for env in staging development; do
  out=$("$PLATFORM/tools/provision.sh" trust "$env" 2>&1) && pass "provision.sh trust $env: $(echo "$out" | cut -c1-110)" || fail "trust $env: $out"
done
for ns in "$MQ" "$DEVMQ"; do
  if k -n "$ns" wait --for=condition=Ready vhosts.rabbitmq.com,users.rabbitmq.com,permissions.rabbitmq.com,policies.rabbitmq.com --all --timeout=300s >/dev/null; then
    pass "$ns: Vhost, 11 Users, 11 Permissions and 2 Policies Ready (topology operator over verified HTTPS)"
  else fail "$ns topology not Ready"; k -n "$ns" get vhosts,users,permissions,policies 2>&1 | head -30; fi
done

step "Broker state"
running=$(mqctl "$MQ" rabbitmqctl cluster_status --formatter json | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["running_nodes"]))')
[[ "$running" == 3 ]] && pass "staging cluster: 3 running nodes" || fail "staging running nodes: $running"
pvcs=$(k -n "$MQ" get pvc -o jsonpath='{range .items[*]}{.status.phase}{" "}{end}')
[[ "$pvcs" == "Bound Bound Bound " ]] && pass "staging: one Bound persistent volume per node" || fail "staging PVCs: $pvcs"
pdb=$(k -n "$MQ" get pdb ems-rabbitmq -o jsonpath='{.status.expectedPods}/{.status.disruptionsAllowed}')
[[ "$pdb" == "3/1" ]] && pass "staging PodDisruptionBudget covers 3 nodes, allows 1 voluntary disruption" || fail "PDB: $pdb"
vh=$(mqctl "$MQ" rabbitmqctl list_vhosts name default_queue_type --formatter json -q)
[[ "$vh" == *'"name":"ems-staging"'*'"default_queue_type":"quorum"'* ]] && pass "vhost ems-staging defaults to quorum queues" || fail "vhosts: $vh"
[[ "$vh" != *ems-development* ]] && pass "staging broker has no development vhost" || fail "staging broker has a development vhost"
users=$(mqctl "$MQ" rabbitmqctl list_users --formatter json -q | python3 -c '
import json,sys; u=json.load(sys.stdin)
print(" ".join(sorted(x["user"]+("["+",".join(x["tags"])+"]" if x["tags"] else "") for x in u if not x["user"].startswith("default_user"))))')
[[ "$users" == "claim document employee ems-replay engagement identity leave notification org recruitment timesheet" ]] \
  && pass "service logins have no management tags: $users" || fail "users: $users"
perm=$(mqctl "$MQ" rabbitmqctl list_permissions -p ems-staging --formatter json -q | python3 -c '
import json,sys; p={x["user"]:x for x in json.load(sys.stdin)}; print(p["identity"]["read"], "|", p["ems-replay"]["configure"] or "(none)", p["ems-replay"]["write"])')
info "permissions on ems-staging: identity read $perm"
pol=$(mqctl "$MQ" rabbitmqctl list_policies -p ems-staging --formatter json -q | python3 -c 'import json,sys; print(" ".join(sorted(p["name"]+"="+p["pattern"] for p in json.load(sys.stdin))))')
[[ "$pol" == *ems-parked*ems-work* ]] && pass "policies: $pol" || fail "policies: $pol"
lst=$(mqctl "$MQ" rabbitmq-diagnostics listeners -q)
[[ "$lst" == *5671*"amqp/ssl"* || "$lst" == *"amqp/ssl"*5671* ]] && pass "AMQPS listener on 5671" || fail "listeners: $lst"

# --- 3. Network --------------------------------------------------------------------------------
step "Ports reachable only by whom they are for"
for ns in "$APPNS" "$DEVNS" "$MQ" "$DEVMQ"; do
  k -n "$ns" create configmap verify-probe --from-file=probe.jar="$WORK/probe.jar" --dry-run=client -o yaml | k apply -f - >/dev/null
done
k apply -f "$HERE/deps.yaml" >/dev/null
curl_pod "$APPNS" svc-net "app.kubernetes.io/component=domain-service,app.kubernetes.io/name=verify-net"
curl_pod ems-test-monitoring mon-net "app=verify-net"
curl_pod ems-test-deps other-net "app=verify-net"
curl_pod "$DEVNS" dev-net "app.kubernetes.io/component=domain-service,app.kubernetes.io/name=verify-net"
r=$(reach "$APPNS" svc-net "https://$HOST:5671/"); [[ $r != 28 && $r != 7 ]] && pass "staging service pod → staging AMQPS 5671: reachable (curl $r)" || fail "service → 5671: $r"
for port in 5672 15672 15671 15691; do
  r=$(reach "$APPNS" svc-net "http://$HOST:$port/"); [[ $r == 28 ]] && pass "staging service pod → broker $port: blocked" || fail "service → $port: curl $r"
done
r=$(reach "$APPNS" svc-net "https://$DEVHOST:5671/"); [[ $r == 28 ]] && pass "staging service pod → development broker: blocked" || fail "staging → dev broker: $r"
r=$(reach "$DEVNS" dev-net "https://$HOST:5671/"); [[ $r == 28 ]] && pass "development service pod → staging broker: blocked" || fail "dev → staging broker: $r"
r=$(reach "$DEVNS" dev-net "https://$DEVHOST:5671/"); [[ $r != 28 && $r != 7 ]] && pass "development service pod → development AMQPS: reachable" || fail "dev → dev broker: $r"
# Metrics are served over TLS (15691); the scraper verifies the broker with the environment CA.
k -n "$APPNS" get configmap ems-rabbitmq-ca -o jsonpath='{.data.ca\.crt}' | k -n ems-test-monitoring exec -i mon-net -- sh -c 'cat > /tmp/ca.crt'
mcurl() { k -n ems-test-monitoring exec mon-net -- curl -s --cacert /tmp/ca.crt "$@"; }
code=$(mcurl -o /dev/null -w '%{http_code}' -m 8 "https://$HOST:15691/metrics")
[[ "$code" == 200 ]] && pass "monitoring namespace → metrics over verified HTTPS (15691): 200" || fail "metrics from monitoring: $code"
for port in 15672 5671; do
  r=$(reach ems-test-monitoring mon-net "http://$HOST:$port/"); [[ $r == 28 ]] && pass "monitoring namespace → broker $port: blocked" || fail "monitoring → $port: $r"
done
r=$(reach ems-test-deps other-net "https://$HOST:5671/"); [[ $r == 28 ]] && pass "an unrelated namespace → broker 5671: blocked" || fail "other ns → 5671: $r"
k -n ems-test-deps delete pod other-net --wait=false >/dev/null

# --- 4. Logins, permissions and environment isolation ------------------------------------------
step "Restricted logins and vhost isolation"
CA_APP=configmap:ems-rabbitmq-ca
CA_MQ=secret:ems-rabbitmq-server-tls
r=$(probe "$APPNS" notification-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" connect)
[[ $r == OK* ]] && pass "notification login → ems-staging over verified AMQPS: $r" || fail "notification connect: $r"
r=$(probe "$APPNS" identity-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" declare notification.q)
[[ $r == DENIED*403* || $r == DENIED*ACCESS_REFUSED* ]] && pass "identity login cannot declare notification.q (${r:0:90})" || fail "identity declared notification.q: $r"
r=$(probe "$APPNS" identity-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" publish amq.topic x 1 verify.denied)
[[ $r == DENIED* ]] && pass "identity login cannot publish outside ems.events/ems.dlx (amq.topic: ${r:0:70})" || fail "identity published to amq.topic: $r"
r=$(probe "$APPNS" notification-rabbitmq $CA_APP "$HOST" ems-development "$STAGING_APP_PROBE" connect)
[[ $r == DENIED* ]] && pass "staging login refused on vhost ems-development (${r:0:90})" || fail "staging login on ems-development: $r"
r=$(probe "$MQ" ems-rabbitmq-user-replay $CA_MQ "$HOST" ems-staging "$TOOL_PROBE" declare verify.x)
[[ $r == DENIED* ]] && pass "replay login cannot declare anything" || fail "replay declared: $r"
r=$(probe "$MQ" ems-rabbitmq-user-replay $CA_MQ "$HOST" ems-staging "$TOOL_PROBE" publish ems.dlx x 1 verify.denied)
[[ $r == DENIED* ]] && pass "replay login cannot publish to ems.dlx" || fail "replay published to ems.dlx: $r"
# Development: same login names, different passwords, its own CA.
k -n "$APPNS" get secret notification-rabbitmq -o json | python3 -c '
import json,sys; s=json.load(sys.stdin); m=s["metadata"]
s["metadata"]={"name":"staging-notification-copy","namespace":"'"$DEVMQ"'"}; print(json.dumps(s))' | k apply -f - >/dev/null
r=$(probe "$DEVMQ" staging-notification-copy $CA_MQ "$DEVHOST" ems-development "$TOOL_PROBE" connect)
[[ $r == DENIED*403* || $r == DENIED*authentication* || $r == DENIED*ACCESS_REFUSED* ]] && pass "staging notification password refused by the development broker (${r:0:80})" || fail "staging password on dev: $r"
r=$(probe "$DEVNS" notification-rabbitmq $CA_APP "$DEVHOST" ems-development "$STAGING_APP_PROBE" connect)
[[ $r == OK* ]] && pass "development notification login → ems-development: $r" || fail "dev connect: $r"
r=$(probe "$DEVNS" notification-rabbitmq $CA_APP "$DEVHOST" ems-staging "$STAGING_APP_PROBE" connect)
[[ $r == DENIED* ]] && pass "development login refused on vhost ems-staging" || fail "dev login on ems-staging: $r"
k -n "$DEVMQ" create configmap staging-ca --from-literal=ca.crt="$(k -n "$APPNS" get configmap ems-rabbitmq-ca -o jsonpath='{.data.ca\.crt}')" --dry-run=client -o yaml | k apply -f - >/dev/null
r=$(probe "$DEVMQ" ems-rabbitmq-user-replay configmap:staging-ca "$DEVHOST" ems-development "$TOOL_PROBE" connect)
[[ $r == ERROR*SSL* || $r == ERROR*Cert* || $r == ERROR*PKIX* || $r == ERROR*Validator* ]] && pass "the staging CA does not validate the development broker (${r:0:80})" || fail "staging CA vs dev broker: $r"
k -n "$DEVMQ" delete secret staging-notification-copy >/dev/null
# Free memory for the application phase: development's checks are done.
k -n "$DEVMQ" delete rabbitmqcluster ems-rabbitmq --wait=false >/dev/null
k -n "$DEVNS" delete pod dev-net --wait=false >/dev/null

# --- 5. Services on the broker ---------------------------------------------------------------
step "Services declare their topology and exchange events with their own logins"
if [[ ! -f "$WORK/deps.env" ]]; then
  printf 'postgres-password=%s\ndb-password=%s\n' "$(openssl rand -hex 16)" "$(openssl rand -hex 16)" > "$WORK/deps.env"
fi
dep() { grep "^$1=" "$WORK/deps.env" | cut -d= -f2-; }
k -n ems-test-deps create secret generic test-deps --from-literal=postgres-password="$(dep postgres-password)" --dry-run=client -o yaml | k apply -f - >/dev/null
k -n ems-test-deps wait --for=condition=Available deploy --all --timeout=300s >/dev/null
psql_admin() { k -n ems-test-deps exec deploy/postgres -- psql -X -q -U admin -d "${2:-admin}" -tAc "$1" 2>&1; }
psql_admin "SELECT 1 FROM pg_roles WHERE rolname='ems_staging'" | grep -q 1 \
  || psql_admin "CREATE ROLE ems_staging LOGIN PASSWORD '$(dep db-password)'" >/dev/null
for db in identity_db_staging notification_db_staging; do
  psql_admin "SELECT 1 FROM pg_database WHERE datname='$db'" | grep -q 1 || psql_admin "CREATE DATABASE $db OWNER ems_staging" >/dev/null
done
(umask 077; printf 'username=ems_staging\npassword=%s\n' "$(dep db-password)" > "$HERE/app/staging/.work/db.env")
[[ -f "$HERE/app/staging/.work/jwt-private.pem" ]] || { openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$HERE/app/staging/.work/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$HERE/app/staging/.work/jwt-private.pem" -pubout -out "$HERE/app/staging/.work/jwt-public.pem"; }
# Gateway API kinds are not installed in this cluster; everything else must apply.
out=$(k apply -k "$HERE/app/staging" 2>&1); bad=$(echo "$out" | grep -i error | grep -v 'no matches for kind "\(Gateway\|HTTPRoute\)"')
[[ -z "$bad" ]] && pass "staging application overlay applied (Gateway API resources skipped: no CRDs here)" || fail "app apply: $bad"
t0=$(now)
if k -n "$APPNS" wait --for=condition=Available deploy/identity-service deploy/notification-service --timeout=900s >/dev/null; then
  pass "identity-service and notification-service Available on the operator-run broker in $(secs "$t0" "$(now)")s"
else fail "services not Available"; k -n "$APPNS" get pods; k -n "$APPNS" logs deploy/notification-service --tail=30; fi

qs=$(mqctl "$MQ" rabbitmqctl list_queues -p ems-staging name type durable policy arguments --formatter json -q)
echo "$qs" > "$WORK/queues.json"
summary=$(python3 - "$WORK/queues.json" <<'EOF'
import json, sys
qs = {q["name"]: q for q in json.load(open(sys.argv[1]))}
want = [f"{p}.{k}" for p in ("identity", "notification") for k in ("q", "retry", "parked")]
missing = [w for w in want if w not in qs]
bad = [n for n in want if n in qs and (qs[n]["type"] != "quorum" or not qs[n]["durable"])]
pol = {n: qs[n].get("policy") for n in want if n in qs}
args = json.dumps(qs.get("notification.q", {}).get("arguments")) + json.dumps(qs.get("notification.retry", {}).get("arguments"))
print("missing=%s bad=%s policies=%s dlx=%s ttl=%s" % (missing, bad, sorted(set(pol.values())),
      "ems.dlx" in args, "10000" in args))
EOF
)
[[ "$summary" == "missing=[] bad=[] policies=['ems-parked', 'ems-work'] dlx=True ttl=True" ]] \
  && pass "QueueFactory topology declared by the services: identity/notification .q/.retry/.parked are durable quorum queues with their DLX/TTL arguments and policies" \
  || fail "queues: $summary"
conns=$(mqctl "$MQ" rabbitmqctl list_connections user vhost ssl --formatter json -q | python3 -c '
import json,sys; print(" ".join(sorted({c["user"]+"@"+c["vhost"]+("+tls" if c["ssl"] else "") for c in json.load(sys.stdin)})))')
[[ "$conns" == "identity@ems-staging+tls notification@ems-staging+tls" ]] && pass "live connections: $conns" || fail "connections: $conns"
r=$(probe "$APPNS" identity-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" get notification.q)
[[ $r == DENIED* ]] && pass "identity login cannot consume notification.q" || fail "identity read notification.q: $r"
k -n "$APPNS" rollout restart deploy/notification-service >/dev/null
if k -n "$APPNS" rollout status deploy/notification-service --timeout=600s >/dev/null; then
  pf=$(k -n "$APPNS" logs deploy/notification-service 2>&1 | grep -c PRECONDITION_FAILED)
  [[ "$pf" == 0 ]] && pass "a restarted service redeclares its existing quorum queues without conflict" || fail "PRECONDITION_FAILED on redeclare"
else fail "notification restart"; fi

curl_pod "$APPNS" api-client "app.kubernetes.io/name=api-gateway,app.kubernetes.io/component=gateway"
PASSWORD='Verify-Passw0rd!2026'
register() { k -n "$APPNS" exec api-client -- curl -s -o /dev/null -w '%{http_code}' -m 15 -X POST http://identity-service:8081/api/auth/register \
  -H 'Content-Type: application/json' -d "{\"email\":\"$1@ems-verify.test\",\"username\":\"$1\",\"password\":\"$PASSWORD\"}"; }
mails() { k -n ems-test-deps exec deploy/mailhog -- wget -qO- "http://127.0.0.1:8025/api/v2/search?kind=to&query=$1@ems-verify.test" 2>/dev/null \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["total"])' 2>/dev/null || echo "?"; }
usera=alpha$(date +%s)
code=$(register "$usera")
for _ in $(seq 1 30); do [[ $(mails "$usera") == 1 ]] && break; sleep 2; done
[[ "$code" == 20* && $(mails "$usera") == 1 ]] && pass "register → identity outbox → AMQPS (identity login) → notification.q (notification login) → mail delivered" \
  || fail "publish/consume: register $code, mails $(mails "$usera")"

# --- 6. Parked message: inspect, replay, no double effect --------------------------------------
step "Parked message replay"
k -n ems-test-deps scale deploy/mailhog --replicas=0 >/dev/null
k -n ems-test-deps wait --for=delete pod -l app=mailhog --timeout=120s >/dev/null 2>&1
userb=bravo$(date +%s)
code=$(register "$userb")
if [[ "$code" == 20* ]] && wait_queue "$MQ" notification.parked 1 120; then
  pass "with SMTP down the verification event failed every retry and was parked (notification.parked = 1)"
else fail "parking: register $code, parked $(queue_field "$MQ" notification.parked messages)"; fi
REPLAY=("$PLATFORM/tools/replay-parked.sh")
export AUDIT_LOG="$WORK/replay-audit.jsonl" IMAGE="$CLIENT_IMAGE" AMQP_CLIENT_JAR="$AMQP_JAR"
rm -f "$AUDIT_LOG"
kubectl config use-context "$CTX" >/dev/null   # replay-parked.sh uses this run's own kubeconfig
for _ in 1 2 3; do insp=$("${REPLAY[@]}" staging inspect notification.parked 2>"$WORK/replay.err"); done
eid=$(echo "$insp" | python3 -c 'import json,sys
for l in sys.stdin:
  r=json.loads(l)
  if r["action"]=="inspected": print(r.get("eventId","")); break')
typ=$(echo "$insp" | grep -o '"type":"[^"]*"' | head -1)
err=$(echo "$insp" | grep -o '"error":"[^"]\{0,80\}' | head -1)
[[ -n "$eid" && "$typ" == '"type":"user.registered"' ]] && pass "inspect shows the parked event ($typ, eventId $eid, $err)" || fail "inspect: $insp $(cat "$WORK/replay.err")"
[[ $(queue_field "$MQ" notification.parked messages) == 1 ]] && pass "inspecting three times consumed nothing (parked still 1; delivery limit lifted by policy)" || fail "inspect changed the queue"
# Keep a copy of the parked message, to replay it a second time later as a duplicate would arrive.
mqctl "$MQ" rabbitmqctl set_permissions -p ems-staging "$(k -n "$MQ" get secret ems-rabbitmq-default-user -o jsonpath='{.data.username}' | base64 -d)" '.*' '.*' '.*' >/dev/null
r1=$(probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging "$TOOL_PROBE" declare verify.hold)
r2=$(probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging "$TOOL_PROBE" copy notification.parked verify.hold)
[[ $r2 == "OK copy 1" ]] && info "test copy of the parked message held in verify.hold (admin login, test only)" || fail "copy for duplicate test: $r1 / $r2"
out=$("${REPLAY[@]}" staging replay notification.parked "$eid" --reason "verify dry run" --dry-run 2>&1)
[[ "$out" == *'"action":"would-replay"'* && $(queue_field "$MQ" notification.parked messages) == 1 ]] && pass "--dry-run names the message and changes nothing" || fail "dry run: $out"
# Replaying before the cause is fixed: the event fails its retries again and is parked again.
out=$("${REPLAY[@]}" staging replay notification.parked "$eid" --reason "verify: replay before the fix" 2>&1)
[[ "$out" == *'"replayed":"1"'* ]] || fail "replay before fix: $out"
wait_queue "$MQ" notification.parked 1 90 && pass "a replay before the cause is fixed simply parks again (nothing lost)" || fail "replay-before-fix: parked $(queue_field "$MQ" notification.parked messages)"
k -n ems-test-deps scale deploy/mailhog --replicas=1 >/dev/null
k -n ems-test-deps wait --for=condition=Available deploy/mailhog --timeout=120s >/dev/null
# Wait until SMTP answers through its Service, as notification-service will reach it.
for _ in $(seq 1 60); do
  k -n ems-test-monitoring exec mon-net -- curl -s -m 3 -o /dev/null smtp://mailhog.ems-test-deps.svc:1025/ && break; sleep 1
done
sleep 3
out=$("${REPLAY[@]}" staging replay notification.parked "$eid" --reason "SMTP restored (verify.sh)" 2>&1)
[[ "$out" == *'"action":"replayed"'* && "$out" == *'"replayed":"1"'* ]] && pass "replayed $eid after the fix (confirmed publish, then ack)" || fail "replay: $out"
for _ in $(seq 1 30); do [[ $(mails "$userb") == 1 ]] && break; sleep 2; done
[[ $(mails "$userb") == 1 && $(queue_field "$MQ" notification.parked messages) == 0 ]] && pass "the replayed event was handled: one verification mail for $userb, parked queue empty" \
  || fail "after replay: mails $(mails "$userb"), parked $(queue_field "$MQ" notification.parked messages)"
pe=$(psql_admin "SELECT count(*) FROM processed_event WHERE event_id='$eid'" notification_db_staging)
[[ "$pe" -ge 1 ]] 2>/dev/null && info "processed_event rows for $eid: $pe" || fail "processed_event rows for $eid: $pe"
# The same message again (a second replay, or a crash between confirm and ack): no second effect.
r=$(probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging "$TOOL_PROBE" move verify.hold notification.parked)
wait_queue "$MQ" notification.parked 1 30 || fail "duplicate not parked: $r"
out=$("${REPLAY[@]}" staging replay notification.parked "$eid" --reason "duplicate replay (verify.sh)" 2>&1)
[[ "$out" == *'"replayed":"1"'* ]] || fail "duplicate replay: $out"
sleep 15
pe2=$(psql_admin "SELECT count(*) FROM processed_event WHERE event_id='$eid'" notification_db_staging)
[[ $(mails "$userb") == 1 && "$pe2" == "$pe" && $(queue_field "$MQ" notification.parked messages) == 0 ]] \
  && pass "replaying the same event again sends no second mail (processed_event deduplication; rows $pe → $pe2)" \
  || fail "duplicate effect: mails $(mails "$userb"), processed_event $pe → $pe2"
out=$("${REPLAY[@]}" staging replay notification.parked 00000000-0000-0000-0000-000000000000 --reason "verify unknown" 2>&1); rc=$?
[[ $rc == 3 && "$out" == *notFound* ]] && pass "an unknown event id is reported and changes nothing (exit 3)" || fail "unknown id: rc=$rc $out"
lines=$(grep -c . "$AUDIT_LOG"); ops=$(python3 -c '
import json,sys; r=[json.loads(l) for l in open(sys.argv[1])]
print(len([x for x in r if x["action"]=="replayed"]), all(x.get("environment")=="staging" and x.get("operator") for x in r))' "$AUDIT_LOG")
[[ "$ops" == "3 True" ]] && pass "audit log: $lines records, 3 replays, each with environment and operator" || fail "audit: $ops"
mqctl "$MQ" rabbitmqctl delete_queue -p ems-staging verify.hold >/dev/null

# --- 7. Node failure ---------------------------------------------------------------------------
step "Broker node failure"
k -n "$APPNS" scale deploy/notification-service --replicas=0 >/dev/null
k -n "$APPNS" wait --for=delete pod -l app.kubernetes.io/name=notification-service --timeout=180s >/dev/null 2>&1
r=$(probe "$APPNS" identity-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" publish ems.events verify.nodeloss 300 verify.nodeloss)
wait_queue "$MQ" notification.q 300 30 && pass "300 persistent events queued for notification ($r)" || fail "queue before failure: $(queue_field "$MQ" notification.q messages)"
leader=$(queue_field "$MQ" notification.q leader); leader_pod=${leader#rabbit@}; leader_pod=${leader_pod%%.*}
info "notification.q leader: $leader_pod"
olduid=$(k -n "$MQ" get pod "$leader_pod" -o jsonpath='{.metadata.uid}')
t0=$(now)
k -n "$MQ" delete pod "$leader_pod" --grace-period=0 --force >/dev/null 2>&1
newleader=""
for _ in $(seq 1 120); do
  nl=$(queue_field "$MQ" notification.q leader 2>/dev/null)
  if [[ -n "$nl" && "$nl" != missing && "$nl" != "$leader" ]]; then newleader=$nl; break; fi
  sleep 0.5
done
t1=$(now)
msgs=$(queue_field "$MQ" notification.q messages)
[[ -n "$newleader" && "$msgs" == 300 ]] && pass "leader $leader_pod killed: new leader ${newleader%%.*} after $(secs "$t0" "$t1")s, all 300 messages present" \
  || fail "after kill: leader '$newleader', messages $msgs"
r=$(probe "$APPNS" identity-rabbitmq $CA_APP "$HOST" ems-staging "$STAGING_APP_PROBE" publish ems.events verify.nodeloss 100 verify.nodeloss)
t2=$(now)
[[ $r == OK* ]] && pass "publishing continues with one node down: $r ($(secs "$t0" "$t2")s after the kill)" || fail "publish during outage: $r"
for _ in $(seq 1 120); do
  uid=$(k -n "$MQ" get pod "$leader_pod" -o jsonpath='{.metadata.uid}' 2>/dev/null)
  [[ -n "$uid" && "$uid" != "$olduid" ]] && break; sleep 1
done
if k -n "$MQ" wait --for=condition=Ready "pod/$leader_pod" --timeout=600s >/dev/null 2>&1; then
  t3=$(now); pass "killed node back and Ready $(secs "$t0" "$t3")s after the kill (same volume)"
else fail "killed node did not return"; fi
sleep 10
running=$(mqctl "$MQ" rabbitmqctl cluster_status --formatter json | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["running_nodes"]))')
online=$(queue_field "$MQ" notification.q online | tr -cd ',' | wc -c)
msgs=$(queue_field "$MQ" notification.q messages)
[[ "$running" == 3 && "$msgs" == 400 ]] && pass "cluster 3/3 running, notification.q holds all 400 messages ($((online + 1)) members online)" \
  || fail "after recovery: running $running, messages $msgs, online $(queue_field "$MQ" notification.q online)"
k -n "$APPNS" get deploy identity-service -o jsonpath='{.status.availableReplicas}' | grep -q 1 && pass "identity-service stayed Available through the node loss" || fail "identity not available"
k -n "$APPNS" scale deploy/notification-service --replicas=1 >/dev/null
k -n "$APPNS" wait --for=condition=Available deploy/notification-service --timeout=600s >/dev/null
wait_queue "$MQ" notification.q 0 180 && pass "notification-service consumed the 400 queued events after recovery" || fail "drain: $(queue_field "$MQ" notification.q messages) left"
userc=charlie$(date +%s); code=$(register "$userc")
for _ in $(seq 1 30); do [[ $(mails "$userc") == 1 ]] && break; sleep 2; done
[[ $(mails "$userc") == 1 ]] && pass "end-to-end delivery works after recovery (identity reconnected)" || fail "post-recovery delivery: $code $(mails "$userc")"

# --- 8. Cutover from classic queues --------------------------------------------------------------
step "Classic-to-quorum cutover by draining (no in-place redeclare)"
admin=$(k -n "$MQ" get secret ems-rabbitmq-default-user -o jsonpath='{.data.username}' | base64 -d)
mqctl "$MQ" rabbitmqctl add_vhost ems-staging-legacy --default-queue-type classic >/dev/null
mqctl "$MQ" rabbitmqctl set_permissions -p ems-staging-legacy "$admin" '.*' '.*' '.*' >/dev/null
probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging-legacy "$TOOL_PROBE" declare-classic notification.q >/dev/null
r=$(probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging-legacy "$TOOL_PROBE" publish "" notification.q 50 verify.cutover)
typ=$(mqctl "$MQ" rabbitmqctl list_queues -p ems-staging-legacy name type messages --formatter json -q)
[[ "$typ" == *'"type":"classic"'*'"messages":50'* || "$typ" == *'"messages":50'*'"type":"classic"'* ]] && info "legacy classic notification.q holds 50 messages" || fail "legacy setup: $typ $r"
r=$(probe "$MQ" ems-rabbitmq-default-user $CA_MQ "$HOST" ems-staging-legacy "$TOOL_PROBE" drain notification.q ems.events notification.retry ems-staging)
sleep 10
left=$(mqctl "$MQ" rabbitmqctl list_queues -p ems-staging-legacy name messages --formatter json -q | python3 -c 'import json,sys; print(json.load(sys.stdin)[0]["messages"])')
[[ $r == "OK drained 50" && "$left" == 0 ]] && wait_queue "$MQ" notification.q 0 60 \
  && pass "50 messages drained from the classic queue to the service's quorum queue (confirm, then ack) and consumed" || fail "drain: $r, legacy left $left"
mqctl "$MQ" rabbitmqctl delete_vhost ems-staging-legacy >/dev/null

# --- 9. Metrics -----------------------------------------------------------------------------------
step "Metrics for alerts"
m=$(mcurl -m 10 "https://$HOST:15691/metrics")
d=$(mcurl -m 10 "https://$HOST:15691/metrics/detailed?family=queue_coarse_metrics&family=queue_consumer_count&vhost=ems-staging")
o=$(k -n ems-test-monitoring exec mon-net -- curl -s -m 10 "http://rabbitmq-cluster-operator-metrics-service.rabbitmq-system.svc:8080/metrics")
missing=""
for name in rabbitmq_alarms_memory_used_watermark rabbitmq_alarms_free_disk_space_watermark rabbitmq_global_messages_unroutable_returned_total; do
  [[ "$m" == *"$name"* ]] || missing+=" $name"; done
for name in rabbitmq_detailed_queue_messages rabbitmq_detailed_queue_messages_ready rabbitmq_detailed_queue_consumers; do
  [[ "$d" == *"$name"* ]] || missing+=" $name"; done
[[ "$o" == *controller_runtime_reconcile_errors_total* ]] || missing+=" controller_runtime_reconcile_errors_total"
[[ -z "$missing" ]] && pass "every broker/operator metric the alert rules use is exported (kube_* ones come from kube-state-metrics)" || fail "metrics missing:$missing"
[[ "$d" == *'queue="notification.parked"'* ]] && pass "per-queue metrics include the parked queues (EmsRabbitmqParkedMessages)" || fail "no parked-queue series"

echo
echo "== $PASSED passed, $FAILED failed"
if [[ "${KEEP:-0}" != 1 ]]; then kind delete cluster --name "$CLUSTER" --kubeconfig "$KUBECONFIG" >/dev/null 2>&1; fi
[[ $FAILED == 0 ]]
