#!/usr/bin/env bash
# Installs the pinned Sealed Secrets controller into the current kubectl context
# (docs/secrets.md#controller). One controller per Kubernetes cluster, in kube-system, where
# kubeseal looks for it by default.
#
#   deploy/platform/sealed-secrets/controller/install.sh [--cache DIR]
#
# The manifest is checked against its pinned sha256 before anything is applied. Re-running is
# safe: server-side apply converges, and the sealing keys (Secrets labelled
# sealedsecrets.bitnami.com/sealed-secrets-key) are never touched by this script.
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

file="$WORK/controller.yaml"
if [[ -n "$CACHE" && -f "$CACHE/controller.yaml" ]]; then cp "$CACHE/controller.yaml" "$file"
else curl -fsSL --retry 5 --retry-all-errors --retry-delay 3 -o "$file" "$SEALED_SECRETS_CONTROLLER_URL"; fi
if ! echo "$SEALED_SECRETS_CONTROLLER_SHA256  $file" | sha256sum -c --quiet -; then
  echo "checksum mismatch for controller.yaml ($SEALED_SECRETS_CONTROLLER_URL); refusing to apply" >&2
  exit 1
fi
if [[ -n "$CACHE" && ! -f "$CACHE/controller.yaml" ]]; then cp "$file" "$CACHE/controller.yaml"; fi

cp "$HERE/controller-patch.yaml" "$WORK/"
cat > "$WORK/kustomization.yaml" <<KUST
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources: [controller.yaml]
patches: [{path: controller-patch.yaml}]
KUST

echo "Sealed Secrets controller $SEALED_SECRETS_VERSION"
kubectl apply --server-side --force-conflicts -k "$WORK" >/dev/null
kubectl -n kube-system rollout status deploy/sealed-secrets-controller --timeout=300s
