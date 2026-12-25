# Recruitment — items 36–38

## PR description and compatibility

Item 36 adds recruitment-service on port **8088**, with its own **recruitment_db**
and gateway prefix `/api/recruitment/**`. Branch `feat/recruitment-service` starts
at local development `9126de8`. Items 37 (vacancies) and 38 (referrals) are implemented below.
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

Referral submission (item 38) calls `VacancyService.requireAcceptingReferrals(id)` inside
its transaction, which row-locks the vacancy against a concurrent close.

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

## Item 38: referrals (implemented)

Branch `feat/referrals`. Where the item 36 contract above differs, this replaces it,
following the item 38 request: there are no DRAFT/WITHDRAWN states, no phone or
referrer note, and HR's outcome is `ACCEPTED` (a recruitment outcome only; it never
creates an employee account). The contract is in `recruitment-service/openapi.json`.

| API (under `/api/recruitment`) | Access | Behaviour |
| --- | --- | --- |
| GET `/referrals/permissions` | Any authenticated user | `{canRefer}`: an active local referrer |
| POST `/vacancies/{vacancyId}/referral-cvs` | Active referrer; vacancy accepting referrals | `{filename,contentType,size}` → upload intent (PDF, 1 B–10 MiB, 5-minute create-only URL) |
| PUT `/referral-cvs/{id}/finalize` | Intent owner | HEAD-verifies size and type. 400 if missing or mismatched, 410 if expired, 503 on storage failure |
| DELETE `/referral-cvs/{id}` | Intent owner | Unattached CVs only (409 otherwise); tombstoned, the object is removed by cleanup |
| POST `/referrals` | Active referrer | `{vacancyId,candidateName,candidateEmail,consentConfirmed:true,cvId}` → 201 owner detail |
| GET `/referrals/me`, `/referrals/{id}`, `/referrals/{id}/cv` | Active referrer, own only | Other users get 404, deactivated referrers 403 |
| GET `/admin/referrals` | HR_MANAGER, SYSTEM_ADMIN | Filters `vacancyId`, `status`, `page`, `limit` |
| GET `/admin/referrals/{id}`, `/admin/referrals/{id}/cv` | HR_MANAGER, SYSTEM_ADMIN | HR detail and a five-minute CV link |
| POST `/admin/referrals/{id}/status` | HR_MANAGER, SYSTEM_ADMIN | `{version,status,note?}` |
| PUT `/admin/referrers` | SYSTEM_ADMIN | Referrer snapshot `{asOf,referrers:[{userId,active}]}` |

The upload route lives under the vacancy because URL-level security reserves the
other POSTs under `/vacancies` for HR. Only the create, open and close routes are
restricted now, by explicit path.

**Lifecycle.** `SUBMITTED → IN_REVIEW → ACCEPTED`. HR can also reject from
SUBMITTED or IN_REVIEW, and rejecting requires a note. ACCEPTED and REJECTED are
terminal. A stale `version` or a disallowed move returns 409. A reviewer cannot
decide a referral they submitted (403), so another HR manager or admin has to.
Each change appends `referral_history (version, status, actor, note)` in the same
transaction. Submission calls `requireAcceptingReferrals` (row lock, OPEN and not
past the closing date), so it serializes with a concurrent close. Closed or
expired vacancies refuse both the upload and the submission with 409.

**Duplicates.** The partial unique index `referral_active_candidate (vacancy_id,
candidate_email_normalized) WHERE status <> 'REJECTED'` allows only one active
referral per vacancy and normalized email (trimmed, lower-cased). The loser of a
concurrent race gets 409. After a rejection the candidate may be referred again.

**What each party sees.** The referrer sees the candidate's name, email, CV and
status history (status and time only). HR sees the same plus `referrerUserId`, the
CV size, who made each change and the internal notes. Other employees and managers
see nothing: 404 on referral routes and 403 on admin routes. The CV object key is
never returned. Each download re-checks ownership or HR role and returns a
five-minute presigned URL for the private `ems-attachments` bucket, under
`recruitment/{referrer}/{vacancy}/{id}`.

**Data kept.** The candidate's name, email and normalized email, the consent time,
and the CV (filename, size, key). There is no phone number, free-text referrer note,
search or ranking. CV checks verify size and content type only; this is **not
malware scanning**, which must be settled before production use.

**Retention.** `REFERRAL_RETENTION_ENABLED` (default `false`) and
`REFERRAL_RETENTION_DAYS` (default 365, minimum 1). When enabled, referrals that were
decided (ACCEPTED or REJECTED) more than that many days ago are anonymized: the CV
is tombstoned and later deleted from storage, candidate fields are cleared, the
normalized email becomes `anonymized:<id>`, and history notes are removed. Status
and timing history stay. Open referrals (SUBMITTED, IN_REVIEW) are never aged out.
Choose the period with the data owner before enabling it. Separately, cleanup
(`ems.recruitment.cv-cleanup-ms`, default 60 s) deletes objects and rows for
abandoned, deleted or unattached intents once their upload URL has expired.

**Events.** `referral.submitted` and `referral.status-changed` go through the outbox
with `referralId, vacancyId, vacancyTitle, referrerUserId, [previousStatus], status,
version`. They carry no candidate name, email, CV key or HR note. notification-service
(`V9__recruitment_notification.sql`) binds `notification.recruitment.q` to those
events plus `user.verified`, and emails only the referrer, once per referral and
outcome, using the templates `referral.submitted|in_review|accepted|rejected`.
Delivery retries with backoff and a stable Message-ID. Its contact snapshot is
seeded from the existing claim contact table, and the templates contain no
candidate data.

### Referrer eligibility and rollout

`referrer_projection(user_id, active, source_at)` is updated by `user.verified`, which
marks the user active. Older observations never overwrite newer ones. Unknown or
inactive users fail closed (403), including on their own reads and downloads. No
identity event reports bans or deactivation, so SYSTEM_ADMIN reconcile is the only
way to revoke someone.

1. Deploy notification-service and recruitment-service so their queues are bound.
   Storage must be enabled (`STORAGE_*` variables; the bucket is created at startup).
2. With a SYSTEM_ADMIN token in `RECRUITMENT_BACKFILL_TOKEN`, review the output of
   `python3 recruitment-service/scripts/backfill_referrers.py --gateway <url>`, then
   run it again with `--apply`. Active means the employee profile is ACTIVE and the
   user is not banned. Re-run it after banning or deactivating anyone.

**Dependencies and compatibility.** No new libraries. Storage uses the existing
ems-common S3 client. Migrations V3 (recruitment) and V9 (notification) only add
tables. The new storage configuration defaults to `STORAGE_ENABLED=true`, so
deployments need the `STORAGE_*` variables. Existing vacancy routes are unchanged.
The frontend adds a referral form on `/vacancies` (shown only when `canRefer` is
true and the vacancy is accepting referrals), `/referrals` and `/referral-review`.
Both pages check permissions on the server before rendering, and they have
navigation and `proxy.ts` entries.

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

## Executed evidence — item 38 (25 December 2026)

- `TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,recruitment-service,notification-service -am verify`
  passed: ems-common 15 (1 skipped), api-gateway 1, notification-service 21,
  recruitment-service 18 (1 skipped: the opt-in browser fixture). Ryuk was disabled only
  because the local Docker host can't pull its image.
- `ReferralIntegrationTest` uses real PostgreSQL 17 and MinIO, with presigned PUTs from
  a real HTTP client. It covers: submit and HR review with history; a different
  employee getting 404 on detail and CV and 403 on HR routes; self-review refused;
  stale, invalid and note-less decisions; two concurrent submissions with different
  email casing (one 201, one 409) and re-referral after rejection; closed and expired
  vacancies; CV and input validation; deactivated referrers; owner DTOs without notes
  or actors; event payloads without PII; retention anonymization and orphan cleanup.
- `RecruitmentNotificationIntegrationTest` covers: one delivery per referral and
  outcome, a mismatched event rejected, waiting for the contact snapshot, retry after
  an SMTP failure, and template wording.
- Browser check (Next dev server, stub gateway, `ReferralBrowserFixtureTest` on
  disposable PostgreSQL and MinIO):
  - Employee 8 submitted a referral with a PDF uploaded directly to MinIO; the form
    refused submission without consent.
  - My referrals showed the history, and the CV link returned the exact bytes.
  - The same email with different case was refused with 409.
  - Employee 9 got 404 on the detail and CV, 403 on admin routes, an empty list, and
    the server-rendered "restricted" message on `/referral-review`.
  - HR 7 moved the referral to in review (Reject was disabled with no note), accepted
    it with an internal note, and after a reload saw the full history and downloaded
    the CV.
  - The referrer's view showed neither the note nor the reviewer.
  - After HR closed the vacancy, new CV intents were refused with 409.
- Frontend: `npx tsc --noEmit`, `npm run lint` (0 errors; the 6 warnings are all in
  files outside this change) and `npm run build` passed.
- Not exercised: the real gateway with RS256 tokens on these routes (the existing
  gateway route test covers the `/api/recruitment/**` prefix), live RabbitMQ delivery
  of referral events into notification-service, real SMTP, and the backfill script
  against a live gateway.
