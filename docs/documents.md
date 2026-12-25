# Document service

`document-service` (port 8090, database `document_db`, gateway route `/api/documents/**`)
holds employee documents: letters, contracts, payslips, certificates and similar files that
HR issues. It is the base for generated letters later.

## What changed

- New module `document-service` in the root `pom.xml`. It follows the existing service pattern:
  - ems-common for shared security, outbox, idempotency and storage;
  - Flyway (the outbox is `V1__outbox.java`, the schema is `V2__documents.sql`);
  - the `development`, `staging` and `production` profiles, with `.env.example`;
  - the same Dockerfile shape as the other services.
- The gateway route is in all three profiles: `DOCUMENT_SERVICE_URL`, default `http://localhost:8090`.
  It is documented in `api-gateway/.env.example`.
- `db/init.sql` already creates `document_db`, so no change is needed there.
- New dependencies: none from outside the repository. The only addition is
  `spring-boot-starter-aspectj`, which is version-managed by Boot and already used by every
  service with `@IdempotentConsumer`. ems-common declares it optional.
- Compatibility: the change is additive. No existing service, event or table changed. The new
  queue `document.q` only reads events that are already published.

## Data

| Table | Purpose |
| --- | --- |
| `document` | Fields:<br>- `owner_user_id`, `category`, `title`, `file_name`, `content_type`, `size_bytes`;<br>- `object_key` (unique, private);<br>- `version` (optimistic concurrency);<br>- `status` (`AVAILABLE`, `ARCHIVED` or `DELETED`);<br>- `legal_hold`;<br>- `created_by`, `created_at` and `updated_at`;<br>- `archived_at`, `retain_until` and `deleted_at`. |
| `document_audit` | Append-only, enforced by a trigger. Records access (`VIEWED`, `DOWNLOAD_URL`, `ACCESS_DENIED`) and administrative changes (`CREATED`, `ARCHIVED`, `RESTORED`, `LEGAL_HOLD_SET`, `LEGAL_HOLD_RELEASED`, `DELETED`). |
| `employee_projection` | The minimum employee facts that future letters need: email, username, active flag, department, name, designation, join date and manager. Each source stream has its own watermark. |

### Storage and access

Files live only in the private `ems-documents` bucket, which ems-common creates at startup.

- No endpoint accepts uploads, object keys or bucket paths, and nothing is written to local disk.
  There is no file browser.
- Object keys are never returned.
- `GET /api/documents/{id}/download` first authorizes the caller and writes an audit row.
  Only then does it return `{url, expiresAt, fileName}`, a signed GET URL valid for
  `DOCUMENTS_DOWNLOAD_URL_TTL` (default 5 minutes, at most 15).
  - This follows the claim-receipt convention: the client asks for a new URL each time.
- An unsigned request for a key gets 403 from storage. So does a signed URL whose key has been
  swapped.

Records are created only inside the service, through `DocumentService.register`, for example by the
future letter generator. Registration checks three things:
- the owner is an active employee in the projection;
- the key is under `documents/{owner}/`;
- the object exists and its stored content type matches.

## API

| Method and path | Who | Notes |
| --- | --- | --- |
| `GET /api/documents/me?page&limit&category` | Any signed-in user | The caller's documents, newest first. Deleted documents are hidden. |
| `GET /api/documents/{id}` | Owner, HR_MANAGER, SYSTEM_ADMIN | Audited as `VIEWED`. |
| `GET /api/documents/{id}/download` | Owner, HR_MANAGER, SYSTEM_ADMIN | Returns a fresh signed URL. Audited. Returns 410 after retention deletion. |
| `GET /api/documents/admin/employees/{userId}/documents` | HR_MANAGER, SYSTEM_ADMIN | `includeDeleted` is optional. |
| `GET /api/documents/admin/{id}/audit` | HR_MANAGER, SYSTEM_ADMIN | Newest first, at most 200 entries. |
| `PATCH /api/documents/admin/{id}/status` | HR_MANAGER, SYSTEM_ADMIN | Body: `{status: ARCHIVED or AVAILABLE, version, reason}`. Returns 409 on a stale version. |
| `PUT /api/documents/admin/{id}/legal-hold` | SYSTEM_ADMIN | Body: `{hold, version, reason}`. |
| `PUT` and `GET /api/documents/admin/employees/{userId}` | SYSTEM_ADMIN | Employee projection bootstrap; see below. |

Anyone other than the owner, HR or an admin gets the same 404 as for a missing id, so ids cannot
be probed. The refusal is still audited as `ACCESS_DENIED`. Authorization is checked by URL in
`SecurityConfig`, then again per method, and ownership is checked in the service. The contract is
in `document-service/openapi.json`, and the frontend types are generated from it.

## Employee projection

Employment facts are owned by their source services. Clients never supply them.

`document.q` binds three events:

| Event | Source | Fields used | Ordered by |
| --- | --- | --- | --- |
| `user.verified` | identity | email, username, active = true | `verifiedAt` |
| `user.assignment.updated` | identity | department | `assignedAt` |
| `employee.profile.updated` | employee-service | name, designation, join date, manager | envelope `occurredAt` |

Event-version handling works on two levels:
- A redelivered event id is skipped by `@IdempotentConsumer("document.employee-projection")`.
- Each stream only applies a timestamp strictly newer than its watermark. An out-of-order or old
  event, or an old snapshot, cannot overwrite newer facts.

The profile snapshot's `departmentId` can lag behind identity's assignment stream, so it is never
used. Avatar and CV object keys are never copied. A malformed event is retried, then parked on
`document.parked` without blocking later events.

### Bootstrap for existing employees

Producers have no replay API. Identity V7's old assignment bootstrap cannot fill a new queue after
the fact. This matches the leave-service procedure in `docs/leave.md`.

1. Start document-service and confirm that `document.q` and its bindings exist.
2. Pause assignment and profile writes, and drain the producer outboxes and queues.
3. As SYSTEM_ADMIN, list users from identity (`GET /api/users?...`, page by page) and read each
   profile from employee-service.
4. For each user, call:

   ```json
   PUT /api/documents/admin/employees/{userId}
   {"asOf":"<time the facts were read>",
    "identity":{"email":"...","username":"...","active":true},
    "assignment":{"departmentId":7},
    "profile":{"firstName":"...","lastName":"...","designationId":5,"joinDate":"2024-02-01","reportingManagerUserId":12}}
   ```

   - Each block is optional.
   - The response says which streams were applied.
   - Repeating a snapshot does nothing.
   - A future `asOf` or self-reporting is rejected.
5. Resume writes.

Never query another service's database for this.

## Retention and deletion policy

- Archiving (HR or admin) keeps the file downloadable and sets
  `retain_until = now + DOCUMENTS_RETENTION_AFTER_ARCHIVE`. The default is `P2555D`, about seven
  years.
- Restoring clears the retention date.
- A legal hold (SYSTEM_ADMIN) blocks deletion until it is released.
- Every change requires the current `version` and a reason, and is audited.
- The deletion job `RetentionJob` runs only when `DOCUMENTS_PURGE_ENABLED=true`. The default is
  false, so **nothing is deleted unless an operator turns it on for that environment**. When enabled:
  - every `DOCUMENTS_PURGE_INTERVAL` (default `1h`), it takes up to `DOCUMENTS_PURGE_BATCH_SIZE`
    documents that are archived, past their retention date and not on hold;
  - for each one, it deletes the object and turns the row into a `DELETED` tombstone, keeping the
    metadata and audit;
  - each document is handled in its own transaction, and a failure is retried on the next run.
- Audit rows are never updated or deleted.

## Frontend

Frontend changes (in the ems-frontend repository):
- "My documents" is at `/documents`: a list with a category filter, status badges, pagination, and
  empty and error states.
- `/documents/{id}` shows the detail and retention information.
- Download requests a fresh signed URL each time, which is shown with its expiry time.
- A missing document and another user's document both show the same "Document not found".
- The navigation item is visible to all roles, and the route is added to the `proxy.ts` matcher.

## Verification

From the backend root, with Docker:

```bash
TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,document-service -am verify
```

These tests use real PostgreSQL, MinIO and RabbitMQ containers and the packaged gateway jar.

- `DocumentIntegrationTest` (PostgreSQL and MinIO) checks that:
  - the empty database migrates (V1 and V2) and health is up;
  - the owner, HR and an admin can read a seeded document, and the signed URL returns its bytes;
  - another employee, DEPARTMENT_HEAD or FINANCE_MANAGER gets 404 with no URL, and every attempt
    is audited;
  - the key alone gets 403 from storage, bucket listing gets 403, a swapped-key signature gets 403,
    and no API takes keys;
  - registration rejects unknown employees, foreign key prefixes and missing objects;
  - bootstrap data is readable, repeats do nothing, stale or future snapshots are rejected, and HR
    or employees get 403;
  - archive, version conflicts, legal hold, retention deletion with a tombstone, and 410 work;
  - the audit table is append-only;
  - in development, staging and production, the gateway (real RS256) returns 200 when
    authenticated and 401 for anonymous, spoofed or invalid requests, and a spoofed
    SYSTEM_ADMIN gets 403.
- `EmployeeProjectionMessagingTest` (RabbitMQ) checks that:
  - the three events build the projection;
  - a duplicate is skipped;
  - older assignment and profile events are ignored;
  - the stale profile `departmentId` is ignored;
  - a malformed event parks while a later one still applies.
- `DocumentBrowserFixtureTest` is opt-in (`DOCUMENT_BROWSER_FIXTURE=true`). It starts a disposable
  backend for browser checks.

Prerequisites not exercised here:
- a real deployment;
- the Docker image build;
- the production retention job against live data;
- the end-to-end bootstrap against running identity and employee services.
