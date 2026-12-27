#!/usr/bin/env bash
# Backs up or restores the controller's sealing keys (docs/secrets.md#sealing-keys).
#
#   deploy/platform/sealed-secrets/controller/keys.sh backup  FILE   # every key, private parts included
#   deploy/platform/sealed-secrets/controller/keys.sh restore FILE   # before (re)installing the controller
#
# Uses the current kubectl context. FILE holds private keys that can decrypt every SealedSecret
# sealed for this cluster: it is written with mode 600, must never be committed, and belongs in
# the offline secret store named in docs/secrets.md. Nothing is printed but key names.
set -euo pipefail

NS=kube-system
LABEL=sealedsecrets.bitnami.com/sealed-secrets-key
[[ $# -eq 2 ]] || { echo "usage: $0 backup|restore FILE" >&2; exit 2; }
action=$1 file=$2

case "$action" in
  backup)
    umask 077
    kubectl -n "$NS" get secret -l "$LABEL" -o json | python3 -c '
import json, sys
keys = json.load(sys.stdin)["items"]
if not keys:
    sys.exit("no sealing keys found in kube-system")
for k in keys:
    m = k["metadata"]
    k["metadata"] = {"name": m["name"], "namespace": m["namespace"], "labels": m.get("labels", {})}
json.dump({"apiVersion": "v1", "kind": "List", "items": keys}, sys.stdout)
print(len(keys), "key(s):", ", ".join(k["metadata"]["name"] for k in keys), file=sys.stderr)
' > "$file"
    echo "backed up to $file (mode $(stat -c %a "$file"))"
    ;;
  restore)
    [[ -s "$file" ]] || { echo "$file is empty or missing" >&2; exit 2; }
    kubectl -n "$NS" apply -f "$file" >/dev/null
    kubectl -n "$NS" get secret -l "$LABEL" -o name
    # A running controller loads keys only at start.
    if kubectl -n "$NS" get deploy sealed-secrets-controller >/dev/null 2>&1; then
      kubectl -n "$NS" rollout restart deploy/sealed-secrets-controller >/dev/null
      kubectl -n "$NS" rollout status deploy/sealed-secrets-controller --timeout=300s
    fi
    ;;
  *) echo "usage: $0 backup|restore FILE" >&2; exit 2 ;;
esac
