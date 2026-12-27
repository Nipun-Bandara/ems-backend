#!/usr/bin/env bash
# Inspect and replay parked messages in one environment (docs/rabbitmq.md#replay).
#
#   tools/replay-parked.sh ENVIRONMENT inspect QUEUE [MAX]
#   tools/replay-parked.sh ENVIRONMENT replay QUEUE EVENT_ID... --reason TEXT [--dry-run]
#   tools/replay-parked.sh ENVIRONMENT replay QUEUE --all --reason TEXT [--max N] [--dry-run]
#
# QUEUE is a <service>.parked queue, e.g. notification.parked. inspect changes nothing. replay
# sends each chosen message back to that service's own work queue only (routing key
# <service>.retry), acknowledging the parked copy only after the broker confirms the new one.
# Fix the cause first: a message that fails again is parked again.
#
# Runs BrokerTool.java as a one-off pod in ems-ENVIRONMENT-rabbitmq, as the restricted ems-replay
# login over verified AMQPS. Every audit record is printed and appended to $AUDIT_LOG (default
# ./rabbitmq-replay-audit.jsonl) with the environment and the Kubernetes identity that ran it.
#
# Needs kubectl, JDK 21+ (javac, jar) and the AMQP client jar: $AMQP_CLIENT_JAR, else the local
# Maven repository (fetched with mvn if missing). The pod runs the notification-service image the
# environment already uses (override with IMAGE=...), which carries a Java runtime and the same
# client library.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
AMQP_CLIENT_VERSION=5.27.1
ENVIRONMENT=${1:-}; COMMAND=${2:-}; QUEUE=${3:-}
case "$ENVIRONMENT" in development|staging|production) ;; *) sed -n '4,6p' "$0" >&2; exit 2 ;; esac
case "$COMMAND" in inspect|replay) ;; *) sed -n '4,6p' "$0" >&2; exit 2 ;; esac
[[ "$QUEUE" =~ ^[a-z]+(\.[a-z]+)*\.parked$ ]] || { echo "QUEUE must be a <service>.parked queue" >&2; exit 2; }
shift 3
MQ_NS=ems-$ENVIRONMENT-rabbitmq
APP_NS=ems-$ENVIRONMENT
AUDIT_LOG=${AUDIT_LOG:-./rabbitmq-replay-audit.jsonl}

REASON=""; ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --reason) REASON=$2; shift 2 ;;
    *) ARGS+=("$1"); shift ;;
  esac
done
if [[ $COMMAND == replay && -z "$REASON" ]]; then echo "replay needs --reason (recorded in the audit log and on the message)" >&2; exit 2; fi
OPERATOR=$(kubectl auth whoami -o 'jsonpath={.status.userInfo.username}' 2>/dev/null || true)
OPERATOR=${OPERATOR:-$(whoami)}
OPERATOR=$(printf '%s' "$OPERATOR" | tr -c 'A-Za-z0-9@._:-' '_')
IMAGE=${IMAGE:-$(kubectl -n "$APP_NS" get deployment notification-service -o 'jsonpath={.spec.template.spec.containers[0].image}')}

WORK=$(mktemp -d)
POD=ems-broker-tool-$(date +%s)
cleanup() { kubectl -n "$MQ_NS" delete pod "$POD" --ignore-not-found --wait=false >/dev/null 2>&1 || true; rm -rf "$WORK"; }
trap cleanup EXIT

# Build the tool against the client library version the services ship.
jar_path=${AMQP_CLIENT_JAR:-$HOME/.m2/repository/com/rabbitmq/amqp-client/$AMQP_CLIENT_VERSION/amqp-client-$AMQP_CLIENT_VERSION.jar}
if [[ ! -f "$jar_path" ]]; then
  mvn -q dependency:get -Dartifact=com.rabbitmq:amqp-client:$AMQP_CLIENT_VERSION >/dev/null
fi
javac --release 21 -d "$WORK/classes" -cp "$jar_path" "$HERE/BrokerTool.java"
jar --create --file "$WORK/broker-tool.jar" -C "$WORK/classes" .
kubectl -n "$MQ_NS" create configmap ems-broker-tool --from-file=broker-tool.jar="$WORK/broker-tool.jar" \
  --dry-run=client -o yaml | kubectl apply -f - >/dev/null

args_json=$(printf '%s\n' "$COMMAND" "$QUEUE" "${ARGS[@]}" | python3 -c 'import json,sys; print(json.dumps([l.rstrip("\n") for l in sys.stdin]))')
kubectl -n "$MQ_NS" apply -f - >/dev/null <<YAML
apiVersion: v1
kind: Pod
metadata:
  name: $POD
  labels:
    ems.io/broker-tool: "true"
    app.kubernetes.io/part-of: ems
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    seccompProfile: {type: RuntimeDefault}
  containers:
    - name: broker-tool
      image: $IMAGE
      command: ["java", "-cp", "/opt/broker-tool/broker-tool.jar:/application/lib/*", "BrokerTool"]
      args: $args_json
      env:
        - {name: JAVA_TOOL_OPTIONS, value: "-XX:+UseSerialGC -Xmx128m -Djava.io.tmpdir=/tmp"}
        - {name: AMQP_HOST, value: ems-rabbitmq.$MQ_NS.svc}
        - {name: AMQP_PORT, value: "5671"}
        - {name: AMQP_VHOST, value: ems-$ENVIRONMENT}
        - {name: AMQP_CREDENTIALS_DIR, value: /etc/ems/login}
        - {name: AMQP_CA_FILE, value: /etc/ems/ca/ca.crt}
        - {name: REPLAY_OPERATOR, value: "$OPERATOR"}
        - {name: REPLAY_REASON, value: $(printf '%s' "$REASON" | python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()))')}
      resources:
        requests: {cpu: 50m, memory: 192Mi}
        limits: {memory: 256Mi}
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        capabilities: {drop: [ALL]}
      volumeMounts:
        - {name: tool, mountPath: /opt/broker-tool, readOnly: true}
        - {name: login, mountPath: /etc/ems/login, readOnly: true}
        - {name: ca, mountPath: /etc/ems/ca, readOnly: true}
        - {name: tmp, mountPath: /tmp}
  volumes:
    - name: tool
      configMap: {name: ems-broker-tool}
    - name: login
      secret: {secretName: ems-rabbitmq-user-replay}
    - name: ca
      secret:
        secretName: ems-rabbitmq-server-tls
        items: [{key: ca.crt, path: ca.crt}]
    - name: tmp
      emptyDir: {}
YAML

for _ in $(seq 1 120); do
  phase=$(kubectl -n "$MQ_NS" get pod "$POD" -o 'jsonpath={.status.phase}' 2>/dev/null || true)
  [[ $phase == Succeeded || $phase == Failed ]] && break
  sleep 1
done
code=$(kubectl -n "$MQ_NS" get pod "$POD" -o 'jsonpath={.status.containerStatuses[0].state.terminated.exitCode}' 2>/dev/null || echo 1)
kubectl -n "$MQ_NS" logs "$POD" 2>&1 | grep -v '^Picked up JAVA_TOOL_OPTIONS' > "$WORK/out" || true
grep '^{' "$WORK/out" | sed "s/^{/{\"environment\":\"$ENVIRONMENT\",\"operator\":\"$OPERATOR\",/" | tee -a "$AUDIT_LOG"
grep -v '^{' "$WORK/out" >&2 || true
exit "${code:-1}"
