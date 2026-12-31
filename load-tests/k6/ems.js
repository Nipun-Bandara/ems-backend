// EMS load scenarios (docs/performance.md). Run through load-tests/run.sh, which passes:
//   RUN          login | mixed
//   SEED         path of load-tests/.state/seed.json (accounts, password, leave type and year)
//   BASE_URL     the gateway (http://127.0.0.1:47080)
//   OUT          directory for summary-<RUN>-<LABEL>.json
//   LABEL        baseline | disruption (mixed only; picks the date range and overdraw account)
//   RAMP, STEADY durations; LOGIN_RATE logins per second
//
// Clients. The gateway allows 50 requests a minute per client address, taken from the first
// X-Forwarded-For entry (api-gateway RateLimitingFilter). Each virtual user is one client with
// its own address and stays well under the limit, like distinct browsers. The one deliberate
// exception is the rate-limit probe in the login run; its 429s are counted as `expected_429`.
//
// Expected conflicts. Two races are part of the mix on purpose: a manager's double approval
// (same version, two keys) and the overdraw burst (more submissions than the balance allows).
// Their 409s are the correct answer, so those requests declare 409 as expected and are counted in
// `expected_409`; any other 409 is an unexpected error.
import http from "k6/http";
import exec from "k6/execution";
import { check, sleep } from "k6";
import { Counter, Trend } from "k6/metrics";

const SEED = JSON.parse(open(__ENV.SEED));
const BASE = __ENV.BASE_URL || "http://127.0.0.1:47080";
const RUN = __ENV.RUN || "mixed";
const LABEL = __ENV.LABEL || "baseline";
const RAMP = __ENV.RAMP || "2m";
const STEADY = __ENV.STEADY || "8m";

const expected409 = new Counter("expected_409");
const expected429 = new Counter("expected_429");
const unexpected = new Counter("unexpected_status");
const decisions = new Counter("decisions");
const submissions = new Counter("submissions");
const workflowSeen = new Trend("async_workflow_client_ms", true);

const MANAGERS = Object.keys(SEED.accounts).filter((k) => /^mgr\d+$/.test(k)).sort();
const EMPLOYEES = Object.keys(SEED.accounts).filter((k) => /^emp\d+$/.test(k)).sort();
const ACTIVE_EMPLOYEES = 20;
const TERMINAL = ["APPROVED", "APPROVAL_FAILED", "CANCELLED"];

export const options = RUN === "login"
  ? {
    scenarios: {
      login: { executor: "constant-arrival-rate", exec: "login", rate: Number(__ENV.LOGIN_RATE || 2), timeUnit: "1s",
        duration: __ENV.LOGIN_DURATION || "2m", preAllocatedVUs: 10, maxVUs: 20 },
      limiter: { executor: "per-vu-iterations", exec: "limiter", vus: 1, iterations: 1, startTime: "10s" },
    },
    thresholds: {
      "http_req_duration{kind:login}": ["p(95)<1000"],
      "http_req_failed{scenario:login}": ["rate<0.01"],
      unexpected_status: ["count<1"],
    },
    summaryTrendStats: ["avg", "min", "med", "p(90)", "p(95)", "p(99)", "max", "count"],
  }
  : {
    scenarios: {
      users: {
        executor: "ramping-vus", exec: "user", startVUs: 0,
        stages: [{ duration: RAMP, target: MANAGERS.length + ACTIVE_EMPLOYEES }, { duration: STEADY, target: MANAGERS.length + ACTIVE_EMPLOYEES }, { duration: "30s", target: 0 }],
        gracefulRampDown: "30s",
      },
    },
    thresholds: {
      "http_req_duration{kind:read}": ["p(95)<500"],
      "http_req_duration{kind:mutation}": ["p(95)<1000"],
      http_req_failed: ["rate<0.01"],
    },
    summaryTrendStats: ["avg", "min", "med", "p(90)", "p(95)", "p(99)", "max", "count"],
  };

// --- plumbing --------------------------------------------------------------------------------
const clientAddress = (n) => `10.${RUN === "login" ? 61 : 60}.${Math.floor(n / 250) % 250}.${(n % 250) + 1}`;

function request(method, path, { token, body, name, kind, expect = [200, 201, 202, 204], ip }) {
  const params = {
    headers: { "Content-Type": "application/json", "X-Forwarded-For": ip },
    tags: { name, kind },
    responseCallback: http.expectedStatuses(...expect),
    timeout: "30s",
  };
  if (token) params.headers.Authorization = `Bearer ${token}`;
  const res = http.request(method, `${BASE}${path}`, body === undefined ? null : JSON.stringify(body), params);
  if (!expect.includes(res.status)) unexpected.add(1, { name, status: String(res.status) });
  return res;
}

const json = (res) => { try { return res.json(); } catch (e) { return null; } };
const uuid = () => "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
  const r = (Math.random() * 16) | 0; return (c === "x" ? r : (r & 0x3) | 0x8).toString(16);
});

function signIn(key, ip) {
  const a = SEED.accounts[key];
  const res = request("POST", "/api/auth/login", { body: { email: a.email, password: SEED.password }, name: "login", kind: "login", ip });
  check(res, { "login 200": (r) => r.status === 200 });
  return json(res) ? json(res).token : null;
}

// Working days of the load year, Mondays to Fridays; the seed configures no holidays.
function workingDays(fromMonth) {
  const out = [];
  for (let d = new Date(Date.UTC(SEED.year, fromMonth, 1)); d.getUTCFullYear() === SEED.year; d.setUTCDate(d.getUTCDate() + 1)) {
    const w = d.getUTCDay();
    if (w !== 0 && w !== 6) out.push(d.toISOString().slice(0, 10));
  }
  return out;
}

// --- login run -------------------------------------------------------------------------------
const ALL = Object.keys(SEED.accounts).sort();

export function login() {
  const n = exec.scenario.iterationInTest;
  signIn(ALL[n % ALL.length], clientAddress(1000 + n));
}

// One client sends 60 requests at once: the limiter must answer 429 for those over 50 in its
// window (fewer if the burst straddles a minute boundary). Counted, never an error.
export function limiter() {
  const ip = "10.61.250.250";
  const reqs = [];
  for (let i = 0; i < 60; i++) {
    reqs.push(["GET", `${BASE}/api/leaves/calendar`, null, {
      headers: { "X-Forwarded-For": ip }, tags: { name: "limiter-probe", kind: "probe" },
      responseCallback: http.expectedStatuses(401, 429),
    }]);
  }
  const res = http.batch(reqs);
  const limited = res.filter((r) => r.status === 429).length;
  expected429.add(limited);
  check(limited, { "rate limiter answered 429 above 50/min for one client": (l) => l >= 1 });
}

// --- mixed run: 5 managers and 20 employees, each a VU and a client ------------------------
let me = null; // per VU: { key, token, ip, dates, workflows }

function identity() {
  if (me) return me;
  const v = exec.vu.idInTest; // 1..25 within this single scenario
  const key = v <= MANAGERS.length ? MANAGERS[v - 1]
    // Active employees spread over the managers: 4 of each manager's 8 reports.
    : EMPLOYEES[((v - MANAGERS.length - 1) % MANAGERS.length) * 8 + Math.floor((v - MANAGERS.length - 1) / MANAGERS.length)];
  const ip = clientAddress(v + (LABEL === "disruption" ? 100 : 0));
  me = { key, ip, token: signIn(key, ip), workflows: [], dates: workingDays(LABEL === "disruption" ? 6 : 0), next: 0, done: {} };
  return me;
}

export function user() {
  const u = identity();
  if (!u.token) { sleep(5); me = null; return; }
  if (u.key.startsWith("mgr")) manager(u); else employee(u);
}

function employee(u) {
  const r = Math.random();
  if (r < 0.30) request("GET", "/api/engagement/dashboard/me", { token: u.token, name: "dashboard", kind: "read", ip: u.ip });
  else if (r < 0.50) request("GET", `/api/leaves/balances/me?year=${SEED.year}`, { token: u.token, name: "balances", kind: "read", ip: u.ip });
  else if (r < 0.65) request("GET", "/api/leaves/requests/me", { token: u.token, name: "my-requests", kind: "read", ip: u.ip });
  else if (r < 0.75) request("GET", "/api/notifications/me?page=0&limit=20", { token: u.token, name: "notifications", kind: "read", ip: u.ip });
  else if (r < 0.90) request("GET", "/api/notifications/unread-count", { token: u.token, name: "unread-count", kind: "read", ip: u.ip });
  else if (u.next < u.dates.length) {
    const date = u.dates[u.next++];
    const res = request("POST", "/api/leaves/requests", {
      token: u.token, name: "submit", kind: "mutation", ip: u.ip,
      body: { typeId: SEED.leaveTypeId, startDate: date, endDate: date, dayFraction: "FULL", reason: "load test", idempotencyKey: uuid() },
    });
    if (res.status === 201) submissions.add(1);
  }
  sleep(3 + Math.random() * 3);
}

function manager(u) {
  // The first manager also runs the overdraw burst once, a minute into the steady phase.
  if (u.key === MANAGERS[0] && !u.done.overdraw && exec.instance.currentTestRunDuration > 60000) {
    u.done.overdraw = true;
    overdraw();
  }
  const inbox = json(request("GET", "/api/leaves/requests/inbox", { token: u.token, name: "inbox", kind: "read", ip: u.ip })) || [];
  const pending = inbox.filter((q) => q.status === "PENDING").slice(0, 3);
  for (const q of pending) {
    const roll = Math.random();
    if (roll < 0.15) {
      // Double approval: two keys, one version. Exactly one may start the workflow.
      const body = () => JSON.stringify({ version: q.version, idempotencyKey: uuid(), reason: "load test" });
      const params = { headers: { "Content-Type": "application/json", "X-Forwarded-For": u.ip, Authorization: `Bearer ${u.token}` },
        tags: { name: "approve-race", kind: "mutation" }, responseCallback: http.expectedStatuses(202, 409) };
      const [a, b] = http.batch([["POST", `${BASE}/api/leaves/requests/${q.id}/approve`, body(), params],
        ["POST", `${BASE}/api/leaves/requests/${q.id}/approve`, body(), params]]);
      const statuses = [a.status, b.status].sort().join(",");
      check(statuses, { "double approval: one 202, one 409": (s) => s === "202,409" });
      [a, b].forEach((r) => { if (r.status === 409) expected409.add(1); else if (r.status !== 202) unexpected.add(1, { name: "approve-race", status: String(r.status) }); });
      const won = [a, b].find((r) => r.status === 202);
      if (won) { decisions.add(1); u.workflows.push({ id: json(won).id, t0: Date.now() }); }
    } else if (roll < 0.85) {
      const res = request("POST", `/api/leaves/requests/${q.id}/approve`, {
        token: u.token, name: "approve", kind: "mutation", ip: u.ip, expect: [202],
        body: { version: q.version, idempotencyKey: uuid(), reason: "load test" },
      });
      if (res.status === 202) { decisions.add(1); u.workflows.push({ id: json(res).id, t0: Date.now() }); }
    } else {
      const res = request("POST", `/api/leaves/requests/${q.id}/reject`, {
        token: u.token, name: "reject", kind: "mutation", ip: u.ip, body: { reason: "load test", idempotencyKey: uuid() },
      });
      if (res.status === 200) decisions.add(1);
    }
  }
  // Follow started approvals as the UI does: read the workflow until it is terminal.
  const still = [];
  for (const w of u.workflows.slice(0, 4)) {
    const s = json(request("GET", `/api/leaves/workflows/${w.id}`, { token: u.token, name: "workflow", kind: "read", ip: u.ip }));
    if (s && TERMINAL.includes(s.state)) workflowSeen.add(Date.now() - w.t0, { state: s.state });
    else still.push(w);
  }
  u.workflows = still.concat(u.workflows.slice(4));
  sleep(3 + Math.random() * 2);
}

// Eight submissions at once against a 3-day balance: exactly 3 may be accepted.
function overdraw() {
  const key = LABEL === "disruption" ? "overdraw2" : "overdraw1";
  const ip = clientAddress(240 + (LABEL === "disruption" ? 1 : 0));
  const token = signIn(key, ip);
  const days = workingDays(LABEL === "disruption" ? 9 : 3).slice(0, 8);
  const params = { headers: { "Content-Type": "application/json", "X-Forwarded-For": ip, Authorization: `Bearer ${token}` },
    tags: { name: "overdraw", kind: "mutation" }, responseCallback: http.expectedStatuses(201, 409) };
  const res = http.batch(days.map((d) => ["POST", `${BASE}/api/leaves/requests`, JSON.stringify({
    typeId: SEED.leaveTypeId, startDate: d, endDate: d, dayFraction: "FULL", reason: "overdraw race", idempotencyKey: uuid(),
  }), params]));
  const accepted = res.filter((r) => r.status === 201).length;
  res.forEach((r) => { if (r.status === 409) expected409.add(1); else if (r.status !== 201) unexpected.add(1, { name: "overdraw", status: String(r.status) }); });
  check(accepted, { "overdraw burst: exactly 3 of 8 accepted": (n) => n === 3 });
}

export function handleSummary(data) {
  const out = __ENV.OUT || ".";
  const name = RUN === "login" ? "login" : `mixed-${LABEL}`;
  return { [`${out}/summary-${name}.json`]: JSON.stringify(data, null, 1), stdout: "\n" };
}
