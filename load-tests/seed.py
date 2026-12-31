#!/usr/bin/env python3
"""Seed the disposable load-test stack (docs/performance.md, "Dataset").

Everything goes through the public API (register, the e-mailed verification link, role
assignment, profiles, leave setup), like ems-frontend's e2e seed. One step is SQL: the first
SYSTEM_ADMIN, exactly as docs/identity.md tells operators to bootstrap an environment.

The accounts are test-only and exist nowhere but the ems-load containers, which keep everything
in tmpfs. Their password is generated here and written only to load-tests/.state/seed.json
(gitignored), which the k6 scenarios read.

Dataset: 1 department; 1 SYSTEM_ADMIN; 1 HR_MANAGER; 5 managers (DEPARTMENT_HEAD), each the
reporting manager of 8 employees (40 EMPLOYEE accounts); 2 "overdraw" employees with a 3-day
entitlement for the balance race. Every employee has an ANNUAL entitlement for the load year.
"""
import json
import os
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
STATE = HERE / ".state"
GATEWAY = "http://127.0.0.1:47080"
MAILHOG = "http://127.0.0.1:48025"
PG = "ems-load-postgres"
MANAGERS, PER_MANAGER, OVERDRAW = 5, 8, 2
LOAD_YEAR = int(os.environ.get("LOAD_YEAR", time.gmtime().tm_year + 1))
DAYS, OVERDRAW_DAYS = "60.00", "3.00"
DATABASES = ["identity_db", "org_db", "employee_db", "leave_db", "engagement_db", "notification_db"]

_client = 0


def xff():
    """A distinct client address per request: the gateway allows 50 requests a minute per client."""
    global _client
    _client += 1
    return f"10.250.{_client // 250 % 250}.{_client % 250 + 1}"


def api(method, route, token=None, body=None, expect=(200, 201, 202, 204)):
    req = urllib.request.Request(GATEWAY + route, method=method,
                                 data=None if body is None else json.dumps(body).encode())
    req.add_header("Content-Type", "application/json")
    req.add_header("X-Forwarded-For", xff())
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            status, text = r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        status, text = e.code, e.read().decode()
    if status not in expect:
        raise RuntimeError(f"{method} {route} -> {status}: {text[:300]}")
    return json.loads(text) if text else None


def wait_for(what, fn, timeout=90, interval=1.0):
    deadline, last = time.time() + timeout, None
    while time.time() < deadline:
        try:
            v = fn()
            if v:
                return v
        except Exception as e:  # retried until the deadline: replicas arrive by event
            last = e
        time.sleep(interval)
    raise RuntimeError(f"timed out waiting for {what}: {last}")


def psql(db, sql):
    out = subprocess.run(["docker", "exec", PG, "psql", "-U", "ems", "-d", db, "-tAc", sql],
                         capture_output=True, text=True, check=True)
    return out.stdout.strip()


def assert_load_target():
    names = subprocess.run(["docker", "inspect", "-f", '{{index .Config.Labels "com.docker.compose.project"}}', PG],
                           capture_output=True, text=True)
    if names.stdout.strip() != "ems-load" or psql("postgres", "SELECT 1 FROM pg_database WHERE datname='ems_load_guard'") != "1":
        sys.exit("seed: refusing: ems-load-postgres is not the load-test stack (no ems_load_guard)")


def verification_token(email):
    def find():
        q = urllib.parse.urlencode({"kind": "to", "query": email})
        with urllib.request.urlopen(f"{MAILHOG}/api/v2/search?{q}", timeout=10) as r:
            items = json.load(r).get("items", [])
        for m in items:
            body = m["Content"]["Body"]
            if "quoted-printable" in "".join(m["Content"]["Headers"].get("Content-Transfer-Encoding", [""])).lower():
                body = re.sub(r"=\r?\n", "", body)
                body = re.sub(r"=([0-9A-F]{2})", lambda x: chr(int(x.group(1), 16)), body)
            t = re.search(r"token=([A-Za-z0-9_\-.~%]+)", body)
            if t:
                return urllib.parse.unquote(t.group(1))
        return None
    return wait_for(f"verification mail for {email}", find)


def settled(timeout=180):
    """Every outbox row published and every queue empty, three checks in a row."""
    quiet = [0]

    def check():
        pending = 0
        for db in DATABASES:
            if psql(db, "SELECT to_regclass('public.outbox_event') IS NOT NULL") == "t":
                pending += int(psql(db, "SELECT count(*) FROM outbox_event WHERE sent_at IS NULL"))
        q = subprocess.run(["docker", "exec", "ems-load-rabbitmq", "rabbitmqctl", "-q", "list_queues", "messages", "--no-table-headers"],
                           capture_output=True, text=True, check=True).stdout.split()
        pending += sum(int(v) for v in q)
        quiet[0] = quiet[0] + 1 if pending == 0 else 0
        return quiet[0] >= 3
    wait_for("events to settle", check, timeout=timeout)


def main():
    assert_load_target()
    STATE.mkdir(exist_ok=True)
    password = "Load-" + secrets.token_urlsafe(18)
    accounts = {"admin": {"role": "SYSTEM_ADMIN"}, "hr": {"role": "HR_MANAGER"}}
    for m in range(1, MANAGERS + 1):
        accounts[f"mgr{m}"] = {"role": "DEPARTMENT_HEAD"}
    for e in range(1, MANAGERS * PER_MANAGER + 1):
        accounts[f"emp{e:02d}"] = {"role": "EMPLOYEE", "manager": f"mgr{(e - 1) // PER_MANAGER + 1}"}
    for o in range(1, OVERDRAW + 1):
        accounts[f"overdraw{o}"] = {"role": "EMPLOYEE", "manager": "mgr1", "days": OVERDRAW_DAYS}
    for key, a in accounts.items():
        a["email"] = f"{key}@load.test"
        a["username"] = f"load-{key}"

    t0 = time.time()
    for key, a in accounts.items():
        a["id"] = api("POST", "/api/auth/register", body={"email": a["email"], "username": a["username"], "password": password})["userId"]
    for a in accounts.values():
        api("GET", "/api/auth/verify?token=" + urllib.parse.quote(verification_token(a["email"])))
    print(f"  {len(accounts)} accounts registered and verified")

    psql("identity_db", "INSERT INTO user_roles (role_id, user_id, assigned_at) SELECT r.role_id, "
         f"{accounts['admin']['id']}, now() FROM roles r WHERE r.role_name = 'SYSTEM_ADMIN' ON CONFLICT DO NOTHING")
    login = lambda key: api("POST", "/api/auth/login", body={"email": accounts[key]["email"], "password": password})["token"]
    admin = login("admin")
    dept = api("POST", "/api/departments", admin, {"departmentName": "Load Engineering", "description": "load test"})
    department_id = dept.get("departmentId") or dept.get("id")
    for key, a in accounts.items():
        if key != "admin":
            wait_for(f"assignment of {key}", lambda a=a: api("PUT", f"/api/users/{a['id']}/assignment", admin,
                                                            {"role": a["role"], "departmentId": department_id}) is None or True)
    hr = login("hr")
    for key, a in accounts.items():
        body = {"firstName": key.capitalize(), "lastName": "Load", "joinDate": "2024-01-15"}
        if "manager" in a:
            body["reportingManagerUserId"] = accounts[a["manager"]]["id"]
        wait_for(f"profile of {key}", lambda body=body, a=a: api("PUT", f"/api/employees/{a['id']}", hr, body) is None or True)
    settled()
    print("  roles, department and profiles in place")

    leave_type = api("POST", "/api/leaves/types", hr, {"code": "ANNUAL", "name": "Annual leave", "active": True})
    for key, a in accounts.items():
        if a["role"] == "EMPLOYEE":
            wait_for(f"entitlement {key}", lambda a=a, key=key: api("POST", "/api/leaves/entitlements", hr, {
                "employeeId": a["id"], "typeId": leave_type["id"], "year": LOAD_YEAR,
                "days": a.get("days", DAYS), "reason": "load-test seed"}) or True)
    settled()

    (STATE / "seed.json").write_text(json.dumps({
        "password": password, "year": LOAD_YEAR, "leaveTypeId": leave_type["id"], "departmentId": department_id,
        "accounts": {k: {"id": a["id"], "email": a["email"], "role": a["role"], "manager": a.get("manager")}
                     for k, a in accounts.items()},
    }, indent=2))
    os.chmod(STATE / "seed.json", 0o600)
    print(f"  seeded in {time.time() - t0:.0f} s: leave year {LOAD_YEAR}, {sum(a['role'] == 'EMPLOYEE' for a in accounts.values())} employees")


if __name__ == "__main__":
    main()
