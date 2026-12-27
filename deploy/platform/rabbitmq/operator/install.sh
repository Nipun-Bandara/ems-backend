#!/usr/bin/env bash
# Installs the pinned RabbitMQ operators into the current kubectl context (docs/rabbitmq.md#operators):
# cert-manager (if absent, at the version pinned for the PostgreSQL platform), the RabbitMQ
# Cluster Operator and the Messaging Topology Operator (with trust for the environment CAs).
#
#   deploy/platform/rabbitmq/operator/install.sh [--cache DIR]
#
# Every manifest is checked against its pinned sha256 before anything is applied. Re-running is
# safe: server-side apply converges and never deletes a CRD, so existing RabbitmqClusters, their
# volumes and their topology are untouched.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=/dev/null
source "$HERE/../../postgres/operator/versions.env"
# shellcheck source=/dev/null
source "$HERE/versions.env"

CACHE=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --cache) CACHE=$2; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

fetch() { # name url sha256
  local file="$WORK/$1"
  if [[ -n "$CACHE" && -f "$CACHE/$1" ]]; then cp "$CACHE/$1" "$file"; else curl -fsSL --retry 5 --retry-all-errors --retry-delay 3 -o "$file" "$2"; fi
  if ! echo "$3  $file" | sha256sum -c --quiet -; then
    echo "checksum mismatch for $1 ($2); refusing to apply" >&2
    exit 1
  fi
  if [[ -n "$CACHE" && ! -f "$CACHE/$1" ]]; then cp "$file" "$CACHE/$1"; fi
}

if ! kubectl get deploy -n cert-manager cert-manager-webhook >/dev/null 2>&1; then
  fetch cert-manager.yaml "$CERT_MANAGER_URL" "$CERT_MANAGER_SHA256"
  echo "cert-manager $CERT_MANAGER_VERSION"
  kubectl apply --server-side -f "$WORK/cert-manager.yaml" >/dev/null
fi
kubectl -n cert-manager rollout status deploy/cert-manager deploy/cert-manager-webhook deploy/cert-manager-cainjector --timeout=300s

fetch cluster-operator.yaml "$CLUSTER_OPERATOR_URL" "$CLUSTER_OPERATOR_SHA256"
fetch topology-operator.yaml "$TOPOLOGY_OPERATOR_URL" "$TOPOLOGY_OPERATOR_SHA256"

echo "RabbitMQ Cluster Operator $CLUSTER_OPERATOR_VERSION"
kubectl apply --server-side -f "$WORK/cluster-operator.yaml" >/dev/null
kubectl -n rabbitmq-system rollout status deploy/rabbitmq-cluster-operator --timeout=300s

echo "Messaging Topology Operator $TOPOLOGY_OPERATOR_VERSION"
# Its webhook certificate comes from cert-manager, whose own webhook must be serving first.
for _ in $(seq 1 30); do
  kubectl apply --server-side -f "$WORK/topology-operator.yaml" >/dev/null 2>&1 && break
  sleep 5
done
kubectl apply --server-side -f "$WORK/topology-operator.yaml" >/dev/null
# Trust for the brokers' environment CAs (see topology-operator-trust.yaml).
kubectl -n rabbitmq-system patch deployment messaging-topology-operator --type strategic \
  --patch-file "$HERE/topology-operator-trust.yaml" >/dev/null
kubectl -n rabbitmq-system rollout status deploy/messaging-topology-operator --timeout=300s
