# Recruitment — items 36–38

## PR description and compatibility

Item 36 adds recruitment-service on port **8088**, with its own **recruitment_db**
and gateway prefix `/api/recruitment/**`. Branch `feat/recruitment-service` starts
at local development `9126de8`. Recruitment remains in scope by default; items 37
(vacancies) and 38 (referrals) are specified below and are not implemented yet.
No public applicant portal, interview scheduling, candidate ranking, frontend or
dashboard changes are included.

Inspected actual item 26 code: org-service ProjectService/TeamService,
ProjectController, membership filtering and transactional OutboxPublisher events.
Inspected item 35 code: claim-service ReceiptController/ReceiptService, receipt
migration and common StorageService, including owner/reviewer checks, create-only
size-bound upload intents, HEAD verification, finalization and private downloads.
Recruitment must not inherit project/team membership as authority over candidates.
Managers and department heads have no candidate access merely from those roles.

Dependencies reuse parent-managed Java 21, Spring Boot 4.0.8 and Spring Cloud
2025.1.3: ems-common for gateway identity, correlation IDs, errors and outbox;
MVC/JSON/security for HTTP; JPA/PostgreSQL for common outbox persistence; Flyway
and its PostgreSQL driver for migrations; AMQP for common outbox delivery;
actuator for health. Tests reuse MVC and Testcontainers PostgreSQL/JUnit. No new
library versions or shared-common changes. Storage remains disabled until item
38 needs attachments; no new storage client or bucket is introduced here.
V1 extends the existing OutboxSchemaMigration, creating outbox_event and
processed_event in recruitment_db. Existing databases and migrations are unchanged.

There are no domain records, ownership checks, employee replicas, consumers or
bootstrap endpoints in this foundation. They are unnecessary for the ping/admin
policy. Before item 38 enables writes, add only the local eligibility projection
specified below. Never query employee_db, identity_db or org_db from this service.
No credentials, deployment or live-data changes are part of this PR.

## Current API and security boundary

| Method/path | Permission | Result |
| --- | --- | --- |
| GET `/api/recruitment/ping` | Any authenticated gateway identity | 200 `{ "service":"recruitment-service", "status":"ok", "userId":"42" }` |
| GET `/api/recruitment/admin/ping` | HR_MANAGER or SYSTEM_ADMIN | Same response |
| GET `/actuator/health` | Health probe | Actuator health |

Anonymous API requests return 401; authenticated non-HR/admin requests to
`/api/recruitment/admin/**` return 403 in the common error format. Method security
also protects the admin ping. All future administration routes live under that
prefix and retain the same policy. Unknown resources expose no candidate data.
The gateway verifies RS256 tokens and replaces client identity headers. The service
uses common GatewayAuthenticationFilter and must be reachable only on the private
service network. Sending X-User headers directly to the service is trusted traffic,
not a public authentication mechanism. CORS/rate limiting remain at the gateway.

## Item 37: vacancies (implemented)

Branch `feat/vacancies`. This replaces the vacancy contract drafted in item 36 where
they differ: there is no CANCELLED state, writes share `/api/recruitment/vacancies`
instead of `/admin/vacancies`, and `departmentId` is required to publish.
The machine-readable contract is `recruitment-service/openapi.json`.

| API (under `/api/recruitment`) | Access | Behaviour |
| --- | --- | --- |
| GET `/vacancies` | Any authenticated user | Paginated. Employees get only OPEN, unexpired rows; HR/admin get all. Filters `published`, `status`, `departmentId`, `employmentType`, `q`, `page` (from 0), `limit` (1–100, default 20) |
| GET `/vacancies/{id}` | Any authenticated user | 404 for employees unless OPEN and unexpired |
| POST `/vacancies` | HR_MANAGER, SYSTEM_ADMIN | 201 DRAFT |
| PUT `/vacancies/{id}` | HR_MANAGER, SYSTEM_ADMIN | Requires `version`; DRAFT or OPEN |
| POST `/vacancies/{id}/open`, `/close` | HR_MANAGER, SYSTEM_ADMIN | Body `{version}` |
| GET `/departments` | Any authenticated user | Active departments from the local projection |
| PUT `/admin/departments` | SYSTEM_ADMIN | Backfill `{asOf, departments:[{departmentId,name}]}` |

Lifecycle is `DRAFT → OPEN → CLOSED`. CLOSED is terminal and nothing is hard-deleted.
A draft needs only title and description. Opening, and every edit while OPEN, requires
an active department, location, employment type, 1–1000 openings and a closing date
from today to two years ahead. The closing date is inclusive in
`RECRUITMENT_TIMEZONE` (default `Asia/Colombo`). Expiry is evaluated on read: the
status stays OPEN and no event is emitted.

Stale versions and disallowed transitions return 409. Each change writes
`vacancy_audit` (actor, action, version, snapshot) in the same transaction.
`vacancy.opened`, `vacancy.updated` and `vacancy.closed` go through the outbox; edits to
drafts emit nothing, and payloads omit the description. Text is stored as plain text
and rendered escaped; control characters are rejected.

**For item 38:** call `VacancyService.requireAcceptingReferrals(id)` inside the
submission transaction (it row-locks against a concurrent close), and reference
`vacancy(id)` with `ON DELETE RESTRICT`. No referral endpoint exists yet, so refusal of a
real referral cannot be exercised end to end until then.

### Department projection and rollout

`department_projection` holds id, name, deleted flag and `source_at`, its version
(the event's `occurredAt`, or the snapshot's `asOf`). Older data never overwrites newer
data. The `recruitment.q` queue consumes `department.created`, `.renamed` and `.deleted`.
A backfill must list **every** department: known ones it omits are marked deleted if the
snapshot is newer. There is no cross-database query or foreign key.

1. Deploy recruitment-service so that `recruitment.q` is bound.
2. With a SYSTEM_ADMIN token in `RECRUITMENT_BACKFILL_TOKEN`, review the output of
   `python3 recruitment-service/scripts/backfill_departments.py --gateway <url>`, then
   repeat with `--apply`. Re-running it is safe.

New dependencies, all parent-managed: Spring validation and AspectJ starters (the latter
for `@IdempotentConsumer`) and the Testcontainers RabbitMQ test module. Migration V2 is
additive. The frontend adds `/vacancies` and `/vacancy-management`, plus their navigation
and `proxy.ts` entries.

## Item 38 contract: referrals and candidate privacy (future)

A referral belongs permanently to the authenticated submitting user. The request
cannot choose `referrerUserId`, transfer ownership, or select an object key.
HR/admin may review a submitted referral; they may not impersonate a referrer.
Candidate PII is limited to `candidateName` (1–200), `candidateEmail` (valid,
max 254), optional `candidatePhone` (max 40), and `referrerNote` (max 2000).
Submission requires `consentConfirmed=true` and a finalized CV. No global
candidate directory, duplicate-candidate search or ranking endpoint is allowed.

| API | Access and contract |
| --- | --- |
| POST `/referrals` | Active local employee; `{vacancyId,candidateName,candidateEmail,candidatePhone?,referrerNote?,consentConfirmed}`; 201 owned DRAFT |
| PUT `/referrals/{id}` | Active owner, DRAFT only; `{version,...candidate fields,consentConfirmed}`; 200 owner detail |
| GET `/referrals/me` | Active owner; only own referrals; paginated owner summaries |
| GET `/referrals/{id}` | Active owner only; 200 owner detail, otherwise 404 |
| POST `/referrals/{id}/submit` | Active owner; `{version}`; OPEN vacancy and finalized CV required; 200 owner detail |
| POST `/referrals/{id}/withdraw` | Active owner; `{version}`; 200 owner detail |
| GET `/admin/referrals` | HR/admin; submitted and later states only; filter vacancy/status; paginated restricted HR summaries |
| GET `/admin/referrals/{id}` | HR/admin; submitted and later only; 200 HR detail; DRAFT is 404 |
| POST `/admin/referrals/{id}/transitions` | HR/admin; `{version,status,reason?}`; 200 HR detail |

Lifecycle: `DRAFT → SUBMITTED` by owner; `DRAFT → WITHDRAWN` by owner;
`SUBMITTED → WITHDRAWN` or `UNDER_REVIEW → WITHDRAWN` by owner;
`SUBMITTED → UNDER_REVIEW` by HR/admin;
`SUBMITTED → REJECTED` or `UNDER_REVIEW → REJECTED` by HR/admin;
`UNDER_REVIEW → HIRED` by HR/admin. Rejection requires a reason. HIRED, REJECTED,
WITHDRAWN are terminal; no resubmission or hard-delete API. Candidate fields and CV
are immutable after submission. HR decisions on their own referral are forbidden
(403); another HR/admin must review. Audit history and minimal PII-free outbox
status events are committed in the same transaction. Apply the same version/error
rules as vacancies. Serialize submission with vacancy closure/cancellation, and
serialize withdrawal with HR decisions so only one competing mutation succeeds.

| Data | Active submitting referrer | Other employee/manager | HR/admin |
| --- | --- | --- | --- |
| Own candidate fields, CV, own note | Yes, including terminal state | No | Only after submission |
| Status and safe timeline | Own referral only | No | After submission |
| Internal HR notes/decision reasoning | No | No | After submission |
| Someone else's draft | No | No | No |

Owner status history exposes only state/time and a safe reason code; internal
HR comments and reviewer identity never appear in owner DTOs. Use separate owner
and HR response DTOs. Collection filtering must happen in SQL before pagination;
never fetch broadly and filter after serialization. All identifiers and download
routes repeat ownership/state checks; guessing an ID returns 404 for nonowners.
SYSTEM_ADMIN follows the HR privacy boundary, including no access to others'
drafts. No PII in logs, events, actuator output, dashboard aggregates, metrics or
public vacancy DTOs. Permission tests must cover lists, details, mutations and CVs.

CV routes (future): POST `/referrals/{id}/cv/upload-intents` with
`{filename,contentType,size}`; PUT `/referrals/{id}/cv/{intentId}/finalize`;
GET `/referrals/{id}/cv/{intentId}/download`; DELETE
`/referrals/{id}/cv/{intentId}`. Upload/finalize/delete are active-owner DRAFT-only;
download is active-owner or HR/admin after submission, excluding others' drafts.
Use common StorageService, private `ems-attachments`, server keys under
`recruitment/{owner}/{referral}/{intent}`, PDF only, 1–10 MiB, five-minute URLs,
exact content length and `If-None-Match: *`. HEAD must verify size/type and expiry
before finalization; submit requires finalized metadata. Responses follow item
35's intent/attachment/download shapes, never expose raw keys, and never accept
an arbitrary key. Tombstone deletions and retry orphan cleanup after outstanding
PUT URLs expire. Storage failure is 503; expired intent is 410. Content type/HEAD
validation is not malware scanning; any scanning requirement must be resolved
before enabling CV uploads in production.

Before enabling referrals, implement a recruitment-owned employee eligibility
projection keyed by identity `userId`, containing only `active` and ordered source
timestamps. Consume the existing authoritative identity/employee events with
common IdempotentConsumer and a dedicated durable queue; confirm actual payloads
then, handle deletion/revocation and prevent older bootstrap/events overwriting
newer state. Unknown/inactive referrers fail closed, including reads/downloads.
HR administration relies on trusted token roles, not a client-supplied role or
team projection. Ownership relies on the immutable stored referrer userId.
If history is not replayable, add SYSTEM_ADMIN-only reconciliation plus a local
bootstrap tool using authorized service APIs (never shared-database reads).
Define snapshot ordering and test revocation, duplicates and late events before
acceptance. No bootstrap or projection is needed for item 36.

Pagination for future lists: `page=0`, `limit=20` (1–100), stable createdAt/id
ordering; response `{items,hasNext,hasPrevious}`. Owner DTO includes referral id,
vacancyId, permitted candidate fields, status, version, timestamps and safe history.
HR DTO adds referrerUserId and internal history only on authorized HR routes.
Retention/anonymization periods require an owner-approved policy before production;
no destructive retention job is introduced by this foundation.

## Local setup and verification

Use installed JDK 21/Maven 3.8+. Supply recruitment-service/.env.development from
.env.example with local PostgreSQL and RabbitMQ credentials. The existing
`db/init.sql` provisions recruitment_db on a fresh infrastructure stack; an
existing volume may need an operator to provision that database separately.
Do not reset volumes or delete data. Compose provisioning changes are outside
this task's allowed paths. Restrict direct service access to the gateway network.
`RECRUITMENT_SERVICE_URL` defaults to http://localhost:8088 in development,
staging and production; set it to the private service URL in deployed environments.
After the focused build below, run from the backend root:
`java -jar recruitment-service/target/recruitment-service-0.0.1-SNAPSHOT.jar`.
The development profile imports recruitment-service/.env.development from there.

Focused verification: `mvn -B -pl ems-common,api-gateway,recruitment-service -am verify`.
Build the gateway in the same reactor: the recruitment test launches its packaged
JAR with a disposable RSA/JWKS server, verifies every route profile against the
real recruitment HTTP server, rejects anonymous/invalid tokens and tests that an
EMPLOYEE JWT cannot spoof SYSTEM_ADMIN via client headers. Database tests migrate
an empty disposable PostgreSQL 17 database and verify both common outbox tables.
No production identity, PostgreSQL, RabbitMQ or object storage is used by these tests.

If recruitment is explicitly deferred later, skip **36–38 together**, remove its
module/routes and explicitly remove any downstream recruitment dashboard/test
assumptions in the same authorized change. No deferral was requested here.

## Executed evidence — 29 October 2026 (Asia/Colombo)

- Installed toolchain: OpenJDK 21.0.12.1, Maven 3.8.7, Docker 29.9.2.
- Full reactor baseline `mvn -B clean verify` with Docker access: **BUILD SUCCESS**,
  all 11 modules including recruitment; 208 tests reported, 204 executed, zero
  failures/errors, four existing opt-in skips (common StorageIntegrationTest and
  leave/timesheet/claim browser fixtures). Item 35 ReceiptIntegrationTest ran all
  three tests successfully against disposable PostgreSQL/MinIO. The full build
  emitted existing connection-pool/worker-shutdown diagnostics during teardown;
  all module results were SUCCESS.
- Focused reactor `mvn -B -pl ems-common,api-gateway,recruitment-service -am verify`:
  **BUILD SUCCESS**. Recruitment: 3 tests, zero failures/errors/skips; common:
  15 reported, 14 executed, one pre-existing opt-in storage test skipped;
  gateway: one test passed. Recruitment JAR packaged and Spotless check passed.
- Disposable PostgreSQL 17.11 started empty; V1 migrated successfully; both common
  outbox tables were queried successfully with zero rows.
- Real packaged gateway in development, staging and production: authenticated ping
  200 with JWT userId 42 despite spoofed userId 999; anonymous/spoofed and invalid
  token requests 401; EMPLOYEE JWT plus forged SYSTEM_ADMIN header on admin ping
  403; supplied correlation ID preserved. MockMvc additionally checked HR_MANAGER
  and SYSTEM_ADMIN 200, and employee/department-head/missing/lookalike roles 403.
- Initial sandboxed baseline attempt failed at Docker access. Retried with Docker
  access; no application source workaround or skipped test was used for that failure.

The focused test disables recruitment messaging and storage because there are no
recruitment domain events or attachments yet. It uses generated RSA keys/JWKS,
not the live identity service. Production networking, real login/JWKS, service
credentials, database provisioning and recruitment-specific RabbitMQ delivery
remain external prerequisites; no deployment or live-service end-to-end test was
performed. Shared storage's opt-in test was not enabled by these commands.

## Executed evidence — item 37 (25 December 2026)

- `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,recruitment-service -am verify`:
  **BUILD SUCCESS**, Spotless clean. Recruitment: 3 existing + 6 `VacancyIntegrationTest` +
  1 `VacancyMessagingIntegrationTest`, zero failures; the browser fixture is opt-in. Ryuk was
  disabled only because its helper image could not be pulled offline; the postgres:17 and
  rabbitmq:4-management images were already local. An earlier run found that an HR manager
  sending an invalid body to the SYSTEM_ADMIN-only backfill got 400 rather than 403; fixed
  with a URL rule in `SecurityConfig`.
- Covered by tests: drafts private, open then employee lists/gets it, expired and closed hidden,
  `requireAcceptingReferrals` refuses draft/closed/expired, employee writes 403, invalid
  openings/dates/department refused at publish, stale version 409, event order
  opened/updated/closed with no draft events, department projection ordering and backfill,
  and RabbitMQ consume/publish with no description in the event.
- Browser (real recruitment-service and PostgreSQL via a throwaway stub gateway, Next dev
  server): HR created a draft containing HTML, saved it, opened it; an employee saw nothing
  while it was a draft (list empty, get 404, writes 403), then found it once open; the
  HTML rendered as text with no image element; the employee was refused `/vacancy-management`
  server-side. Close and edit controls were covered by API tests, not clicked in the browser.
- Frontend: `tsc --noEmit` clean, `npm run build` succeeds, ESLint 0 errors (6 warnings).
- Not exercised: referral refusal end to end (item 38), the real identity/gateway login,
  a live org-service department event or backfill, and deployment.
