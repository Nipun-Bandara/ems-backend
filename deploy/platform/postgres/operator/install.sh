#!/usr/bin/env bash
# Installs the pinned PostgreSQL platform operators into the current kubectl context
# (docs/postgres.md#operators): cert-manager, CloudNativePG and the Barman Cloud plugin.
#
#   deploy/platform/postgres/operator/install.sh [--cache DIR]
#
# Every manifest is checked against versions.env before anything is applied. Re-running is safe:
# server-side apply converges to the pinned versions and never deletes a CRD, so existing
# Cluster, Backup and Database resources (and their volumes) are untouched.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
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
  if [[ -n "$CACHE" && -f "$CACHE/$1" ]]; then
    cp "$CACHE/$1" "$file"
  else
    curl -fsSL --retry 3 -o "$file" "$2"
  fi
  if ! echo "$3  $file" | sha256sum -c --quiet -; then
    echo "checksum mismatch for $1 ($2); refusing to apply" >&2
    exit 1
  fi
  if [[ -n "$CACHE" && ! -f "$CACHE/$1" ]]; then cp "$file" "$CACHE/$1"; fi
}

fetch cert-manager.yaml "$CERT_MANAGER_URL" "$CERT_MANAGER_SHA256"
fetch cnpg.yaml "$CNPG_URL" "$CNPG_SHA256"
fetch barman-cloud.yaml "$BARMAN_PLUGIN_URL" "$BARMAN_PLUGIN_SHA256"

echo "cert-manager $CERT_MANAGER_VERSION"
kubectl apply --server-side -f "$WORK/cert-manager.yaml" >/dev/null
kubectl -n cert-manager rollout status deploy/cert-manager deploy/cert-manager-webhook deploy/cert-manager-cainjector --timeout=300s

echo "CloudNativePG $CNPG_VERSION"
kubectl apply --server-side -f "$WORK/cnpg.yaml" >/dev/null
kubectl -n cnpg-system rollout status deploy/cnpg-controller-manager --timeout=300s

echo "Barman Cloud plugin $BARMAN_PLUGIN_VERSION"
# The plugin's certificates come from cert-manager; its webhook must be serving first.
for _ in $(seq 1 30); do
  kubectl apply --server-side -f "$WORK/barman-cloud.yaml" >/dev/null 2>&1 && break
  sleep 5
done
kubectl apply --server-side -f "$WORK/barman-cloud.yaml" >/dev/null
kubectl -n cnpg-system rollout status deploy/barman-cloud --timeout=300s
