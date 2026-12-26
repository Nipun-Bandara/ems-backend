#!/usr/bin/env bash
# Database credentials and trust for one EMS environment (docs/postgres.md#provisioning).
#
#   deploy/database/provision.sh credentials ENVIRONMENT   # before applying the cluster overlay
#   deploy/database/provision.sh trust ENVIRONMENT         # once the cluster's CA is issued
#
# ENVIRONMENT is development, staging or production: application namespace ems-ENVIRONMENT,
# database namespace ems-ENVIRONMENT-postgres. Both must exist.
#
# credentials: for each service, two logins: <svc>_app (runtime, data access only) and
#   <svc>_migrator (owns the database, used only by the migration Job). Each password is held in
#   two Secrets with the same value: ems-<svc>-{app,migrator} in the database namespace (read by
#   CloudNativePG to set the role's password) and <svc>-service-db{,-migrator} in the
#   application namespace (read by the pods). Missing ones are generated; existing ones are never
#   changed (rotate by updating both copies, docs/postgres.md#rotation). Passwords are never
#   printed or passed on a command line. A platform with a secret manager can create the same
#   Secrets itself instead.
# trust: copies the public CA certificate (not the key) into ConfigMap ems-postgres-ca in the
#   application namespace, which services and migration Jobs use for sslmode=verify-full.
set -euo pipefail

SERVICES=(identity employee org leave timesheet claim recruitment engagement document notification)
MODE=${1:-}; ENVIRONMENT=${2:-}
case "$ENVIRONMENT" in development|staging|production) ;; *) sed -n '4,5p' "$0" >&2; exit 2 ;; esac
APP_NS=ems-$ENVIRONMENT
DB_NS=ems-$ENVIRONMENT-postgres
for ns in "$APP_NS" "$DB_NS"; do
  kubectl get namespace "$ns" >/dev/null || { echo "namespace $ns does not exist" >&2; exit 1; }
done
umask 077
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

secret_password() { # namespace name key -> writes the decoded value to $WORK/password, or fails
  local value
  value=$(kubectl get secret "$2" -n "$1" -o "jsonpath={.data.$3}" 2>/dev/null) || return 1
  [[ -n "$value" ]] || return 1
  printf '%s' "$value" | base64 -d > "$WORK/password"
}

credentials() {
  local svc kind role db_secret app_secret
  for svc in "${SERVICES[@]}"; do
    for kind in app migrator; do
      role="${svc}_${kind}"
      db_secret="ems-${svc}-${kind}"
      app_secret="${svc}-service-db"; [[ $kind == migrator ]] && app_secret+="-migrator"
      if secret_password "$DB_NS" "$db_secret" password; then src=existing
      elif secret_password "$APP_NS" "$app_secret" password; then src=copied
      else openssl rand -hex 24 | tr -d '\n' > "$WORK/password"; src=generated
      fi
      printf '%s' "$role" > "$WORK/username"
      if ! kubectl get secret "$db_secret" -n "$DB_NS" >/dev/null 2>&1; then
        kubectl create secret generic "$db_secret" -n "$DB_NS" --type=kubernetes.io/basic-auth \
          --from-file=username="$WORK/username" --from-file=password="$WORK/password" >/dev/null
        # CloudNativePG re-applies the role password when a labelled Secret changes.
        kubectl label secret "$db_secret" -n "$DB_NS" cnpg.io/reload=true app.kubernetes.io/part-of=ems >/dev/null
      fi
      if ! kubectl get secret "$app_secret" -n "$APP_NS" >/dev/null 2>&1; then
        kubectl create secret generic "$app_secret" -n "$APP_NS" \
          --from-file=username="$WORK/username" --from-file=password="$WORK/password" >/dev/null
        kubectl label secret "$app_secret" -n "$APP_NS" app.kubernetes.io/part-of=ems >/dev/null
      fi
      echo "$role: $src"
    done
  done
  rm -f "$WORK/password" "$WORK/username"
}

trust() {
  local ca
  ca=$(kubectl get secret ems-postgres-ca -n "$DB_NS" -o 'jsonpath={.data.ca\.crt}' 2>/dev/null) || true
  if [[ -z "$ca" ]]; then
    echo "Secret ems-postgres-ca in $DB_NS has no ca.crt yet; apply the cluster overlay and retry" >&2
    exit 1
  fi
  printf '%s' "$ca" | base64 -d > "$WORK/root.crt"
  kubectl create configmap ems-postgres-ca -n "$APP_NS" --from-file=root.crt="$WORK/root.crt" \
    --dry-run=client -o yaml | kubectl label --local -f - app.kubernetes.io/part-of=ems -o yaml \
    | kubectl apply -f - >/dev/null
  echo "ConfigMap ems-postgres-ca in $APP_NS: $(openssl x509 -in "$WORK/root.crt" -noout -subject -enddate | tr '\n' ' ')"
}

case "$MODE" in
  credentials) credentials ;;
  trust) trust ;;
  *) sed -n '4,5p' "$0" >&2; exit 2 ;;
esac
