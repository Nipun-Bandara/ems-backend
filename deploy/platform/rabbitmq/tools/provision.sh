#!/usr/bin/env bash
# Broker credentials and trust for one EMS environment (docs/rabbitmq.md#provisioning).
#
#   deploy/platform/rabbitmq/tools/provision.sh credentials ENVIRONMENT  # before applying the cluster overlay
#   deploy/platform/rabbitmq/tools/provision.sh trust ENVIRONMENT        # once the broker CA is issued
#
# ENVIRONMENT is development, staging or production: application namespace ems-ENVIRONMENT,
# broker namespace ems-ENVIRONMENT-rabbitmq. Both must exist.
#
# credentials: one broker login per service, named after the service. Its password is held in
#   two Secrets with the same value: ems-rabbitmq-user-<svc> in the broker namespace (imported by
#   the Messaging Topology Operator's User) and <svc>-rabbitmq in the application namespace (read
#   by the pods); the broker-side copy carries rabbitmq.com/topology-operator=true, without which
#   the operator refuses to read it. Plus ems-rabbitmq-user-replay (login ems-replay) for tools/replay-parked.sh,
#   which exists only in the broker namespace. Missing ones are generated; existing ones are never
#   changed (rotate by updating both copies; the operator re-syncs the password). Passwords are
#   never printed or passed on a command line.
# trust: copies the public CA certificate (not the key) into ConfigMap ems-rabbitmq-ca in the
#   application namespace (services verify the broker with it) and ems-rabbitmq-ca-ENVIRONMENT in
#   rabbitmq-system (the Messaging Topology Operator verifies the management API with it).
set -euo pipefail

SERVICES=(identity employee org leave timesheet claim recruitment engagement document notification)
MODE=${1:-}; ENVIRONMENT=${2:-}
case "$ENVIRONMENT" in development|staging|production) ;; *) sed -n '4,5p' "$0" >&2; exit 2 ;; esac
APP_NS=ems-$ENVIRONMENT
MQ_NS=ems-$ENVIRONMENT-rabbitmq
for ns in "$APP_NS" "$MQ_NS"; do
  kubectl get namespace "$ns" >/dev/null || { echo "namespace $ns does not exist" >&2; exit 1; }
done
umask 077
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

secret_password() { # namespace name -> writes the decoded password to $WORK/password, or fails
  local value
  value=$(kubectl get secret "$2" -n "$1" -o 'jsonpath={.data.password}' 2>/dev/null) || return 1
  [[ -n "$value" ]] || return 1
  printf '%s' "$value" | base64 -d > "$WORK/password"
}

create_secret() { # namespace name [labels...]
  local ns=$1 name=$2; shift 2
  if ! kubectl get secret "$name" -n "$ns" >/dev/null 2>&1; then
    kubectl create secret generic "$name" -n "$ns" \
      --from-file=username="$WORK/username" --from-file=password="$WORK/password" >/dev/null
  fi
  kubectl label --overwrite secret "$name" -n "$ns" app.kubernetes.io/part-of=ems "$@" >/dev/null
}

credentials() {
  local svc user mq_secret app_secret src
  for svc in "${SERVICES[@]}" replay; do
    user=$svc; [[ $svc == replay ]] && user=ems-replay
    mq_secret=ems-rabbitmq-user-$svc
    app_secret=$svc-rabbitmq
    if secret_password "$MQ_NS" "$mq_secret"; then src=existing
    elif [[ $svc != replay ]] && secret_password "$APP_NS" "$app_secret"; then src=copied
    else openssl rand -hex 24 | tr -d '\n' > "$WORK/password"; src=generated
    fi
    printf '%s' "$user" > "$WORK/username"
    # The Messaging Topology Operator only imports Secrets that carry its label.
    create_secret "$MQ_NS" "$mq_secret" rabbitmq.com/topology-operator=true
    [[ $svc == replay ]] || create_secret "$APP_NS" "$app_secret"
    echo "$user: $src"
  done
  rm -f "$WORK/password" "$WORK/username"
}

trust() {
  local ca before after
  ca=$(kubectl get secret ems-rabbitmq-ca -n "$MQ_NS" -o 'jsonpath={.data.ca\.crt}' 2>/dev/null) || true
  if [[ -z "$ca" ]]; then
    echo "Secret ems-rabbitmq-ca in $MQ_NS has no ca.crt yet; apply the cluster overlay and retry" >&2
    exit 1
  fi
  printf '%s' "$ca" | base64 -d > "$WORK/ca.crt"
  publish() { # namespace name
    kubectl create configmap "$2" -n "$1" --from-file=ca.crt="$WORK/ca.crt" --dry-run=client -o yaml \
      | kubectl label --local -f - app.kubernetes.io/part-of=ems ems.io/environment="$ENVIRONMENT" -o yaml \
      | kubectl apply -f - >/dev/null
  }
  publish "$APP_NS" ems-rabbitmq-ca
  before=$(kubectl get configmap "ems-rabbitmq-ca-$ENVIRONMENT" -n rabbitmq-system -o 'jsonpath={.data.ca\.crt}' 2>/dev/null || true)
  publish rabbitmq-system "ems-rabbitmq-ca-$ENVIRONMENT"
  after=$(kubectl get configmap "ems-rabbitmq-ca-$ENVIRONMENT" -n rabbitmq-system -o 'jsonpath={.data.ca\.crt}')
  if [[ "$before" != "$after" ]]; then
    # The operator loads its trust store once; a new or changed CA needs a restart.
    kubectl -n rabbitmq-system rollout restart deployment messaging-topology-operator >/dev/null
    kubectl -n rabbitmq-system rollout status deployment messaging-topology-operator --timeout=300s >/dev/null
  fi
  echo "ConfigMaps ems-rabbitmq-ca ($APP_NS) and ems-rabbitmq-ca-$ENVIRONMENT (rabbitmq-system): $(openssl x509 -in "$WORK/ca.crt" -noout -subject -enddate | tr '\n' ' ')"
}

case "$MODE" in
  credentials) credentials ;;
  trust) trust ;;
  *) sed -n '4,5p' "$0" >&2; exit 2 ;;
esac
