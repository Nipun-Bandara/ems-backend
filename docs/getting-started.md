# Getting started: from clone to a running EMS

This takes a fresh machine to a running backend and frontend, then walks through sign-in and the
leave demo: an employee asks for a day off, their manager approves it, and the approval reaches the
employee's balance and inbox. About 20 minutes the first time, most of it downloads and the build.

Two other ways to run EMS exist for other purposes:

| You want to… | Use |
|---|---|
| develop and debug (this page) | `docker compose` for the infrastructure, services run on the host |
| run the browser tests, or everything with one command | `npm run e2e:up` in ems-frontend ([ems-frontend docs/testing.md](https://github.com/Nipun-Bandara/ems-frontend/blob/development/docs/testing.md)) |
| measure load | `load-tests/run.sh` ([performance.md](performance.md)) |

The three use separate ports, containers and data, so they can coexist (one at a time on a
laptop with 8 GB of memory).

## Prerequisites

| Tool | Version | Check |
|---|---|---|
| Git | any recent | `git --version` |
| Docker with Compose v2 | Docker 24+ | `docker compose version` |
| JDK | 21 | `java -version` |
| Maven | 3.8+ | `mvn -v` |
| Node.js | 22 (the version CI uses; newer works) | `node -v` |
| curl, jq, python3 | any | used by the demo only |

Memory: about 4 GB free for the infrastructure, the six core services and the frontend.

## 1. Clone both repositories side by side

```bash
git clone https://github.com/Nipun-Bandara/ems-backend.git
```

```bash
git clone https://github.com/Nipun-Bandara/ems-frontend.git
```

The frontend's tooling expects the backend at `../ems-backend` (or `EMS_BACKEND_DIR`).

## 2. Start the infrastructure

```bash
cd ems-backend
docker compose up -d
docker compose ps
```

Wait until all five containers report `(healthy)`: PostgreSQL 5432, RabbitMQ 5672 (UI
[localhost:15672](http://localhost:15672)), Redis 6379, MinIO 9000 (UI
[localhost:9001](http://localhost:9001)) and MailHog 1025 (UI [localhost:8025](http://localhost:8025)).
Their local-only credentials are in `docker-compose.yml`. On its first start PostgreSQL creates one
database per service from `db/init.sql`.

If a port is taken, or a container named `ems-*` already exists, see
[Troubleshooting](#troubleshooting).

## 3. Configure and build the services

Each service reads `<module>/.env.development`. The committed templates already match the
compose stack:

```bash
for m in api-gateway *-service; do [ -f "$m/.env.development" ] || cp "$m/.env.example" "$m/.env.development"; done
```

`.env.development` is gitignored. Keep anything you change there, never in `.env.example`.

```bash
mvn -B -DskipTests package
```

About 1–3 minutes on a laptop once Maven's dependencies are downloaded. Each service creates its own tables with Flyway on start.

## 4. Run the services

The demo needs the **core set**: identity, org, notification, employee, leave and the gateway.
From the repository root, start them in the background, each with a modest heap, logging to
`target/`:

```bash
for m in identity-service org-service notification-service employee-service leave-service api-gateway; do
  JAVA_TOOL_OPTIONS="-Xmx384m" nohup java -jar "$m/target/$m-0.0.1-SNAPSHOT.jar" > "$m/target/run.log" 2>&1 &
done
```

Each is ready when its management port answers (port + 10000):

```bash
for p in 18081 18084 18091 18083 18085 18080; do
  until curl -sf "localhost:$p/actuator/health/readiness" > /dev/null; do sleep 2; done; echo "$p ready"
done
```

Add the others the same way when you need them: `timesheet-service`, `claim-service`,
`recruitment-service`, `engagement-service` (the dashboard) and `document-service` (letters). The
ports are listed in [architecture](architecture/README.md#services-and-data-ownership). To work on
one service in an IDE or with `mvn spring-boot:run`, stop its jar and run it from the module
directory; the `.env.development` file is found either way.

To stop them:

```bash
pkill -f 'target/.*-service-0.0.1-SNAPSHOT.jar|target/api-gateway-0.0.1-SNAPSHOT.jar'
```

## 5. Run the frontend

```bash
cd ../ems-frontend
npm ci
echo 'NEXT_PUBLIC_BASE_URL=http://localhost:8080' > .env.local
npm run dev
```

Open [localhost:3000](http://localhost:3000). The frontend's own README explains its BFF and
generated API types.

## 6. The demo

Three accounts: an administrator, a manager and an employee who reports to the manager. Run this
in a second terminal; it asks once for the password to give all three accounts (at least 8
characters with a letter and a digit).

```bash
GW=http://localhost:8080
read -rs -p "Password for the demo accounts: " PW; echo

call() {  # call METHOD PATH [TOKEN] [JSON]
  curl -sS --fail-with-body -X "$1" "$GW$2" -H 'Content-Type: application/json' \
    ${3:+-H "Authorization: Bearer $3"} ${4:+-d "$4"}
}
register() {  # register EMAIL USERNAME -> user id
  call POST /api/auth/register "" "$(jq -nc --arg e "$1" --arg u "$2" --arg p "$PW" '{email:$e,username:$u,password:$p}')" | jq -r .userId
}
verify() {  # follow the link in the verification e-mail MailHog caught (it can take a few seconds)
  local token="" i
  for i in $(seq 15); do
    token=$(curl -s "http://localhost:8025/api/v2/search?kind=to&query=$1" | python3 -c '
import sys, json, quopri, re
for m in json.load(sys.stdin)["items"]:
    body = m["Content"]["Body"]
    if "quoted-printable" in str(m["Content"]["Headers"].get("Content-Transfer-Encoding", "")).lower():
        body = quopri.decodestring(body.encode()).decode("utf-8", "replace")
    t = re.search(r"token=([A-Za-z0-9_.~%-]+)", body)
    if t: print(t.group(1)); break')
    [ -n "$token" ] && break; sleep 2
  done
  call GET "/api/auth/verify?token=$token" > /dev/null && echo "verified $1"
}
login() { call POST /api/auth/login "" "$(jq -nc --arg e "$1" --arg p "$PW" '{email:$e,password:$p}')" | jq -r .token; }

ADMIN=$(register admin@demo.test demo-admin)
MGR=$(register manager@demo.test demo-manager)
EMP=$(register employee@demo.test demo-employee)
for e in admin manager employee; do verify "$e@demo.test"; done
```

The first administrator is granted in the database, once per environment
([identity.md](identity.md#bootstrapping-the-first-system_admin)):

```bash
docker exec ems-postgres psql -U ems -d identity_db -c "
  INSERT INTO user_roles (role_id, user_id, assigned_at)
  SELECT r.role_id, $ADMIN, now() FROM roles r WHERE r.role_name = 'SYSTEM_ADMIN'
  ON CONFLICT DO NOTHING;"
```

Then everything else goes through the API, as the frontend would:

```bash
A=$(login admin@demo.test)
DEPT=$(call POST /api/departments "$A" '{"departmentName":"Demo","description":"getting started"}' | jq -r '.departmentId // .id')
sleep 3   # identity-service learns the new department from department.created
call PUT "/api/users/$MGR/assignment" "$A" "{\"role\":\"DEPARTMENT_HEAD\",\"departmentId\":$DEPT}" > /dev/null
call PUT "/api/users/$EMP/assignment" "$A" "{\"role\":\"EMPLOYEE\",\"departmentId\":$DEPT}" > /dev/null
sleep 3   # employee-service and leave-service pick the assignments up from events
call PUT "/api/employees/$MGR" "$A" '{"firstName":"Mia","lastName":"Manager","joinDate":"2024-01-15"}' > /dev/null
call PUT "/api/employees/$EMP" "$A" "{\"firstName\":\"Eli\",\"lastName\":\"Employee\",\"joinDate\":\"2024-01-15\",\"reportingManagerUserId\":$MGR}" > /dev/null
sleep 3   # leave-service picks the reporting line up from employee.profile.updated

YEAR=$(( $(date +%Y) + 1 ))
TYPE=$(call POST /api/leaves/types "$A" '{"code":"ANNUAL","name":"Annual leave","active":true}' | jq -r .id)
call POST /api/leaves/entitlements "$A" "{\"employeeId\":$EMP,\"typeId\":\"$TYPE\",\"year\":$YEAR,\"days\":10,\"reason\":\"getting started\"}" > /dev/null
echo "employee $EMP has 10 days of annual leave in $YEAR"
```

The employee asks for one working day, the manager approves it:

```bash
E=$(login employee@demo.test)
DAY=$(python3 -c "import datetime as d; x=d.date($YEAR,2,2); print(x + d.timedelta(days=(7-x.weekday())%7))")  # a Monday
REQ=$(call POST /api/leaves/requests "$E" "{\"typeId\":\"$TYPE\",\"startDate\":\"$DAY\",\"endDate\":\"$DAY\",\"dayFraction\":\"FULL\",\"reason\":\"demo\",\"idempotencyKey\":\"$(uuidgen 2>/dev/null || python3 -c 'import uuid;print(uuid.uuid4())')\"}")
echo "$REQ" | jq '{id, status}'

M=$(login manager@demo.test)
call GET /api/leaves/requests/inbox "$M" | jq '[.[] | {id, status, startDate}]'
ID=$(echo "$REQ" | jq -r .id); VER=$(echo "$REQ" | jq -r .version)
WF=$(call POST "/api/leaves/requests/$ID/approve" "$M" "{\"version\":$VER,\"idempotencyKey\":\"$(python3 -c 'import uuid;print(uuid.uuid4())')\",\"reason\":\"enjoy\"}" | jq -r .id)
for i in 1 2 3 4 5; do sleep 2; S=$(call GET "/api/leaves/workflows/$WF" "$M" | jq -r .state); echo "workflow $S"; [ "$S" = APPROVED ] && break; done

call GET "/api/leaves/balances/me?year=$YEAR" "$E" | jq .
for i in 1 2 3 4 5; do   # the notice follows the approval by a few seconds
  N=$(call GET /api/notifications/me "$E" | jq -c '[.items[] | {kind, title}]'); [ "$N" != "[]" ] && break; sleep 2
done; echo "$N"
```

What you should see:

1. The request is created `PENDING` and appears in the manager's inbox.
2. The approval answers at once with a workflow; a few seconds later the workflow is `APPROVED`
   (the approve call accepted the work, the saga finished it:
   [flows](architecture/flows.md#2-leave-approval-with-compensation)).
3. The employee's balance shows 1 day taken at once. Their inbox gets a "leave approved" notice
   a second or two later, and the e-mail follows: the approval does not wait for notifications
   ([flows, section 2](architecture/flows.md#2-leave-approval-with-compensation)).
4. MailHog ([localhost:8025](http://localhost:8025)) shows the verification and welcome e-mails,
   and the leave-approved e-mail to the employee.

Finally, sign in at [localhost:3000](http://localhost:3000) as `employee@demo.test`. **Leave
Management** shows the request as approved; set **Year** to next year to see the balance (the demo
books a date next year so it is never in the past). The bell shows the notice. Dashboard cards
backed by services outside the core set (engagement, timesheet, claim) stay empty until you start
those services.

## 7. Stop and clean up

```bash
pkill -f 'target/.*-service-0.0.1-SNAPSHOT.jar|target/api-gateway-0.0.1-SNAPSHOT.jar'
docker compose down        # keeps your data
docker compose down -v     # deletes all local data
```

## Troubleshooting

- **`Could not resolve placeholder 'DB_URL'`**: the module has no `.env.development`. Run step 3
  again.
- **A container named `ems-postgres` (or another `ems-*`) already exists**: another checkout's
  stack is using the names. Start that one instead (`docker compose -p ems start`), or remove it
  if you do not need its data.
- **Port already allocated**: something else owns the port. Stop it, or change the host side of
  the mapping in `docker-compose.yml`.
- **A database is missing**: `db/init.sql` runs only on an empty volume. `docker compose down -v`
  recreates it (and deletes local data).
- **Login answers 403 `EMAIL_NOT_VERIFIED`**: open the link in MailHog first.
- **Leave request answers 409 or 422 about the employee**: leave-service has not yet received the
  employee's assignment or profile. Wait a few seconds and retry; check that employee-service and
  leave-service are running.
- **A service exits at start**: read `<module>/target/run.log`. Most often its dependency
  (PostgreSQL, RabbitMQ, MinIO) is not healthy yet.
