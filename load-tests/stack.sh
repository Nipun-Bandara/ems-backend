#!/usr/bin/env bash
# The disposable load-test stack (docs/performance.md): ems-load compose infrastructure plus the
# seven services the scenarios exercise, run from the packaged jars.
#
#   load-tests/stack.sh up        infrastructure, services, then the seed (load-tests/seed.py)
#   load-tests/stack.sh down      stop the services, then `compose down` (tmpfs: all data gone)
#   load-tests/stack.sh status    what is running
#   load-tests/stack.sh restart SERVICE   used by the disruption run
#
# Safety: everything here is addressed by its own container names (ems-load-*), loopback ports
# in the 45xxx-47xxx range and the ems_load_guard database. The development stack
# (docker-compose.yml) and the e2e stack are never touched.
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/.." && pwd)
STATE="$HERE/.state"
LOGS="$STATE/logs"
COMPOSE=(docker compose -f "$HERE/compose.yml" -p ems-load)

# name module http-port management-port database
SERVICES=(
  "identity identity-service 47081 47181 identity_db"
  "org org-service 47084 47184 org_db"
  "notification notification-service 47091 47191 notification_db"
  "employee employee-service 47083 47183 employee_db"
  "leave leave-service 47085 47185 leave_db"
  "engagement engagement-service 47089 47189 engagement_db"
  "gateway api-gateway 47080 47180 -"
)

# Production runs each service in a container limited to 1 CPU and 768 MiB, with
# -XX:MaxRAMPercentage=75 (deploy/k8s/base, */Dockerfile). Seven such heaps do not fit next to
# the stores on the reference laptop, so the heap is capped lower; the CPU count matches the
# limit, which is what sizes the JVM's GC and common thread pools. Full JIT, as in production.
JVM_OPTS=(-Xms128m -Xmx256m -XX:MaxMetaspaceSize=192m -Xss512k -XX:ActiveProcessorCount=1
          -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom)

die() { echo "stack: $*" >&2; exit 1; }
field() { awk -v n="$2" '{print $n}' <<<"$1"; }
service_line() { local s; for s in "${SERVICES[@]}"; do [[ "$(field "$s" 1)" == "$1" ]] && { echo "$s"; return; }; done; die "unknown service $1"; }

service_env() { # NAME -> KEY=VALUE lines for `env -i`
  local line=$1 name port mgmt db
  name=$(field "$line" 1); port=$(field "$line" 3); mgmt=$(field "$line" 4); db=$(field "$line" 5)
  cat <<EOF
PATH=$PATH
HOME=$HOME
SPRING_PROFILES_ACTIVE=development
SERVER_PORT=$port
MANAGEMENT_PORT=$mgmt
DB_USERNAME=ems
DB_PASSWORD=ems_load
RABBITMQ_HOST=127.0.0.1
RABBITMQ_PORT=45672
RABBITMQ_USERNAME=ems
RABBITMQ_PASSWORD=ems_load
SPRING_RABBITMQ_HOST=127.0.0.1
SPRING_RABBITMQ_PORT=45672
SPRING_RABBITMQ_USERNAME=ems
SPRING_RABBITMQ_PASSWORD=ems_load
REDIS_HOST=127.0.0.1
REDIS_PORT=46379
SPRING_DATA_REDIS_HOST=127.0.0.1
SPRING_DATA_REDIS_PORT=46379
STORAGE_ENABLED=true
STORAGE_ENDPOINT=http://127.0.0.1:49000
STORAGE_PUBLIC_ENDPOINT=http://localhost:49000
STORAGE_REGION=us-east-1
STORAGE_ACCESS_KEY=ems_load_minio
STORAGE_SECRET_KEY=ems_load_minio
STORAGE_PATH_STYLE_ACCESS=true
MAIL_HOST=127.0.0.1
MAIL_PORT=41025
MAIL_SMTP_AUTH=false
MAIL_SMTP_STARTTLS=false
MAIL_FROM=no-reply@load.test
FRONTEND_URL=http://localhost:3000
ORGANIZATION_TIMEZONE=Asia/Colombo
ENGAGEMENT_TIMEZONE=Asia/Colombo
EMS_ENVIRONMENT=load
EMS_TRACING_SAMPLING_PROBABILITY=0
JWT_EXPIRATION=3600000
JWT_REFRESH_EXPIRATION=86400000
EOF
  if [[ "$db" != "-" ]]; then
    echo "DB_URL=jdbc:postgresql://127.0.0.1:45432/$db"
    echo "SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:45432/$db"
    echo "SPRING_DATASOURCE_USERNAME=ems"
    echo "SPRING_DATASOURCE_PASSWORD=ems_load"
  fi
  if [[ "$name" == gateway ]]; then
    # The rate limiter stays on, with its Redis: the scenarios model distinct clients instead.
    cat <<EOF
IDENTITY_SERVICE_URL=http://127.0.0.1:47081
ORG_SERVICE_URL=http://127.0.0.1:47084
EMPLOYEE_SERVICE_URL=http://127.0.0.1:47083
LEAVE_SERVICE_URL=http://127.0.0.1:47085
ENGAGEMENT_SERVICE_URL=http://127.0.0.1:47089
NOTIFICATION_SERVICE_URL=http://127.0.0.1:47091
TIMESHEET_SERVICE_URL=http://127.0.0.1:1
CLAIM_SERVICE_URL=http://127.0.0.1:1
RECRUITMENT_SERVICE_URL=http://127.0.0.1:1
DOCUMENT_SERVICE_URL=http://127.0.0.1:1
JWKS_URI=http://127.0.0.1:47081/.well-known/jwks.json
ALLOWED_ORIGINS=http://localhost:3000
EOF
  fi
}

jar_of() { ls "$REPO/$1"/target/"$1"-*.jar 2>/dev/null | grep -v -- '-plain\|-tests' | head -1; }

start_service() { # LINE
  local line=$1 name module jar
  name=$(field "$line" 1); module=$(field "$line" 2)
  jar=$(jar_of "$module"); [[ -n "$jar" ]] || die "no jar for $module: run mvn -B -DskipTests package first"
  mkdir -p "$STATE/run/$name"
  # From a scratch directory, so a developer's .env.development file is never imported.
  (cd "$STATE/run/$name" && mapfile -t env_lines < <(service_env "$line") \
    && exec env -i "${env_lines[@]}" java "${JVM_OPTS[@]}" -jar "$jar" >>"$LOGS/$name.log" 2>&1) &
  echo $! >"$STATE/pids/$name"
}

wait_ready() { # LINE
  local line=$1 name mgmt i
  name=$(field "$line" 1); mgmt=$(field "$line" 4)
  for i in $(seq 1 180); do
    curl -fsS -o /dev/null "http://127.0.0.1:$mgmt/actuator/health/readiness" 2>/dev/null && { echo "  $name ready (:$(field "$line" 3))"; return 0; }
    kill -0 "$(cat "$STATE/pids/$name")" 2>/dev/null || { tail -30 "$LOGS/$name.log" >&2; die "$name exited during startup (log: $LOGS/$name.log)"; }
    sleep 1
  done
  die "$name not ready after 180 s (log: $LOGS/$name.log)"
}

stop_service() { # NAME [SIGNAL]
  local f="$STATE/pids/$1" pid
  [[ -f "$f" ]] || return 0
  pid=$(cat "$f")
  kill "-${2:-TERM}" "$pid" 2>/dev/null || true
  for _ in $(seq 1 30); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
  kill -KILL "$pid" 2>/dev/null || true
  rm -f "$f"
}

up() {
  [[ -z "$(ls "$STATE/pids" 2>/dev/null)" ]] || die "already running (load-tests/stack.sh down first)"
  mkdir -p "$LOGS" "$STATE/pids"
  "${COMPOSE[@]}" up -d --wait
  local line
  for line in "${SERVICES[@]}"; do
    echo "starting $(field "$line" 1)"
    start_service "$line"
    wait_ready "$line"   # one at a time: startup is the memory and CPU peak on a small machine
  done
  python3 "$HERE/seed.py"
}

down() {
  local line
  for line in "${SERVICES[@]}"; do stop_service "$(field "$line" 1)"; done
  "${COMPOSE[@]}" down --remove-orphans
  rm -rf "$STATE/run" "$STATE/pids"
}

status() {
  local line name pid
  "${COMPOSE[@]}" ps --format '{{.Name}}\t{{.Status}}'
  for line in "${SERVICES[@]}"; do
    name=$(field "$line" 1); pid=$(cat "$STATE/pids/$name" 2>/dev/null || true)
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then echo -e "$name\tpid $pid"; else echo -e "$name\tstopped"; fi
  done
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  status) status ;;
  start) start_service "$(service_line "$2")"; wait_ready "$(service_line "$2")" ;;
  kill) stop_service "$2" KILL ;;
  restart) stop_service "$2"; start_service "$(service_line "$2")"; wait_ready "$(service_line "$2")" ;;
  pid) cat "$STATE/pids/$2" ;;
  *) sed -n '2,12p' "$0"; exit 2 ;;
esac
