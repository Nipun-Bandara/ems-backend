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

## Letter requests (item 45)

Employees request letters and HR reviews them. Draft generation is covered in "Letter drafts
(item 46)" and PDF rendering and issue in "Issuing letters (item 47)" below.

### Types, templates and facts

- Types: `EMPLOYMENT_CONFIRMATION` and `SERVICE_LETTER`.
- Templates (`letter_template`) are HR-managed and versioned. Each save adds the next immutable
  version, enforced by a trigger. New requests use the newest version of their type, and a request
  keeps the version it was made with. V3 seeds version 1 of each type.
- Placeholders use `{{name}}` from a fixed catalog (`GET /api/documents/letters/templates/placeholders`):
  - employment facts: `employee.fullName`, `firstName`, `lastName`, `joinDate`, `employmentStatus`,
    `email`, `designationId`, `departmentId`;
  - request and issue values: `request.recipient`, `request.purpose`, `letter.date`.
- A save is refused with 400 for an unknown or malformed placeholder, or when one of the type's
  required placeholders is missing:
  - employment confirmation: full name, join date, employment status and recipient;
  - service letter: full name, join date and recipient.
- Facts come only from the employee projection, which holds what identity and employee-service
  published. The request body has no fact fields; extra JSON is ignored.
  - On submit, the request stores `requestedFacts`. Each fact has its value, source stream and
    that stream's version time (`asOf`). `missingFacts` lists every required fact the records lack.
  - A request is still accepted when facts are missing, and they are shown explicitly.
  - Approval re-reads the facts and stores them as `approvedFacts`. It is **refused (409) while any
    required fact is missing**, so a missing fact never reaches generated content. HR can reject it
    with a reason instead.
  - An employee unknown to the projection cannot submit (409).

### Lifecycle

| Status | Reached by |
| --- | --- |
| REQUESTED | Employee submits. At most one open request per employee and type. |
| REJECTED | HR rejects, with a required reason. |
| APPROVED_FOR_GENERATION | HR approves. |
| CANCELLED | The owner cancels while REQUESTED or APPROVED_FOR_GENERATION. |
| GENERATING | HR queues a draft (item 46). |
| DRAFT_READY | A draft was generated, or HR edited or approved one (item 46). |
| GENERATION_FAILED | A draft job ran out of attempts (item 46). HR can generate again. |
| ISSUED | HR issues a verified PDF of the approved draft (item 47). Final. |

The allowed moves are defined in `LetterStatus`. Preparing a PDF does not change the status.

Each change is a compare-and-set on status and version, done in one transaction with a row in
`letter_request_history`. That table records from, to, actor, reason and time, and is append-only
by trigger. A repeated or concurrent review therefore gets 409 and cannot record a second,
contradictory decision. HR cannot review their own request.

### API

| Method and path | Who |
| --- | --- |
| `GET /api/documents/letters/permissions` | Any signed-in user. Returns `requester`, `reviewer` and the available types. |
| `POST /api/documents/letters` (`{type, purpose, recipient}`) | Active employee |
| `GET /api/documents/letters/me` | Owner |
| `GET /api/documents/letters/{id}` (includes history) | Owner, HR_MANAGER, SYSTEM_ADMIN. Others get 404. |
| `POST /api/documents/letters/{id}/cancel` (`{version}`) | Owner. Others get 404. |
| `GET /api/documents/letters/review?status=` | HR_MANAGER, SYSTEM_ADMIN |
| `POST /api/documents/letters/review/{id}/approve` (`{version}`) | HR_MANAGER, SYSTEM_ADMIN |
| `POST /api/documents/letters/review/{id}/reject` (`{version, reason}`) | HR_MANAGER, SYSTEM_ADMIN |
| `GET` and `POST /api/documents/letters/templates` | HR_MANAGER, SYSTEM_ADMIN |
| `PUT /api/documents/admin/reviewers/{userId}` (`{active, asOf}`) | SYSTEM_ADMIN |

The reviewer list only decides who is notified about new requests; authorization still uses
gateway roles. It follows the same replica convention as claims. Bootstrap it the same way as the
employee projection.

### Events

The service publishes these through its outbox. Payloads carry ids and status only; purpose,
recipient and facts never leave the service.

| Event | Fields |
| --- | --- |
| `letter.requested` | `requestId`, `employeeId`, `letterType`, `status`, `version`, `missingFactCount`, `reviewerIds` |
| `letter.reviewed` | the same, plus `outcome` (`APPROVED` or `REJECTED`) |
| `letter.cancelled` | the same, plus `previousStatus` |
| `document.letter.issued` | `requestId`, `employeeId`, `letterType`, `status` (`ISSUED`), `version`, `documentId`, `issuedAt` (item 47) |

notification-service's inbox binds `letter.requested`, which notifies the active reviewers except
the requester (link `/letters/review`), and `letter.reviewed`, which notifies the owner (link
`/letters`). It also binds `document.letter.issued` (item 47), which tells the owner "Your letter
is ready" (kind `LETTER_ISSUED`, link `/letters`, once per request). The rejection reason is not
copied into the notification. notification-service's
`TargetPath` contract enum gains `/letters` and `/letters/review`. The frontend notification link
allowlist lives outside this item's scope, so until it is updated these notices show without an
"Open" link.

## Letter drafts (item 46)

HR turns an approved request into a draft, edits it if needed, and approves it. Approving a
draft does not issue the letter; that is a separate HR action (item 47).

### Generators

`LetterDraftGenerator` is provider-neutral. A generator sees only `DraftInput`: the letter type,
the approved template version (with its `{{placeholders}}`), the allowed and required placeholder
names and, optionally, the employee's purpose text. It returns structured `DraftFields`
(`subject`, `salutation`, `paragraphs[]`, `closing`) that still contain placeholders. The service
then fills the placeholders from the **approved facts snapshot** (and the request's recipient and
purpose). `{{letter.date}}` stays a placeholder until issue. A fact missing from the snapshot
fails the job; it is never left blank or guessed.

| Generator | When | What leaves the service |
| --- | --- | --- |
| `TEMPLATE` (`TemplateDraftGenerator`) | Default; always available, including when AI is off or down. Deterministic: the approved template version, paragraph by paragraph. | Nothing. |
| `AI` (`AnthropicDraftGenerator`) | Only when HR explicitly picks it and the adapter is configured. | The letter type, the template text with placeholders, the placeholder names and, if `share-purpose` is on, the employee's purpose text. No name, date, email, id or other employee fact. |

The AI adapter uses Anthropic's Messages API through the official Java SDK
(`com.anthropic:anthropic-java`) with JSON structured output (`output_config.format`). The model
is a setting. The default, `claude-opus-5-6`, was checked against Anthropic's models overview
and structured-outputs pages in December 2026 (current, supports structured outputs). Check it
again before enabling AI in an environment. SDK retries are off (`maxRetries(0)`): the job queue
owns retries. No server-side refusal fallback is configured; a refusal fails the attempt
(`provider_refused`) and HR can use the template generator.

Provider data handling: prompts and outputs are processed by the provider under the
organisation's API agreement and retention settings. With structured outputs, the provider
caches the JSON schema (field names only, no employee data) for up to 24 hours. Check the
organisation's data-retention settings before enabling AI.

Untrusted input: the template and the purpose are passed as delimited data
(`<template>`, `<untrusted_purpose>`), with `<` and `>` replaced, and the system prompt says to
ignore instructions in them. The output is not trusted either. `DraftRules.validateGenerated`
rejects a draft that:
- misses a required placeholder or uses one the template does not have, or writes a malformed one;
- writes digits outside placeholders (dates, years, amounts, ids);
- contains contact details, links, money, markup or line breaks inside a field;
- makes employment claims the snapshot does not carry (salary, title words such as senior or
  engineer, contract type, years of service, opinions such as "excellent" or "recommend", and so
  on).

A rejected draft is not stored. The job records `validation_failed` with the rule that failed
(never the draft text), and the attempt is retried until the attempt limit.

### Configuration

`ems.letters.generation.*` (environment variables in brackets):

| Setting | Default | |
| --- | --- | --- |
| `worker-enabled` (`LETTER_GENERATION_WORKER_ENABLED`) | `true` | Runs the job worker in this instance. |
| `poll-interval` | `2s` | |
| `lease` | `3m` | How long an attempt holds a job before another worker may take it over. |
| `timeout` | `60s` | Hard limit for one generator call. Must be shorter than `lease`. |
| `max-attempts` | `3` | 1-10. |
| `retry-backoff` | `30s` | Multiplied by the attempt number. |
| `ai.enabled` (`LETTER_AI_ENABLED`) | `false` | |
| `ai.model` (`LETTER_AI_MODEL`) | `claude-opus-5-6` | |
| `ai.api-key` (`LETTER_AI_API_KEY`) | empty | Server-side secret only. AI stays off without it. |
| `ai.base-url` (`LETTER_AI_BASE_URL`) | empty | For a proxy or a test stub. |
| `ai.max-tokens` | `4000` | |
| `ai.share-purpose` (`LETTER_AI_SHARE_PURPOSE`) | `true` | Set to `false` to send no employee-written text at all. |

The key is never logged, stored, put in an error or returned to a client. `GenerationProperties`
prints it as hidden. Logs carry job and request ids, the generator kind and failure codes only.

### Jobs

`letter_generation_job` is durable:
- `job_key` is `<requestId>:v<request version>` and is unique.
- A partial unique index allows one QUEUED or RUNNING job per request.
- Queuing is a compare-and-set on the request (to GENERATING).

So a repeated or concurrent "generate" creates exactly one job, and the others get 409.

The worker claims a due job with `FOR UPDATE SKIP LOCKED` and a new lease token. Each attempt:
- is bounded by `timeout`;
- on a timeout, provider error or validation failure, is requeued with backoff while attempts
  remain;
- otherwise fails the job and moves the request to GENERATION_FAILED.

Restart recovery: a RUNNING job whose lease expired (its worker stopped) is taken over by the next
claim as a new attempt. If it has no attempts left, it is failed as `worker_lost`. A worker that
finishes after losing its lease changes nothing. A job can produce at most one draft (unique
index).

### Drafts

`letter_draft` versions are immutable (append-only trigger). Each keeps:
- `source` (`TEMPLATE`, `AI`, `HR_EDIT`) and `ai_assisted`;
- `generator_id` and `model`;
- the template id and version;
- the job id;
- for an edit, `based_on_draft_id`;
- the structured fields and the rendered body.

An HR edit is a new version. It inherits the AI-assisted label, the generator and the model. It
must keep every approved fact and the recipient exactly as approved, and may keep no placeholder
other than `{{letter.date}}`.

`letter_draft_approval` records HR's explicit approval of one draft version, and is append-only.
`letter_request.current_draft_id` and `approved_draft_id` point at the newest and the approved
draft. A newer draft (an edit or a regeneration) withdraws the approval. HR cannot generate, edit
or approve a draft of their own request. Drafts are HR-only; the employee sees the status and the
history only.

| Method and path | Who |
| --- | --- |
| `GET /api/documents/letters/review/{id}/generation` (generators, jobs, drafts) | HR_MANAGER, SYSTEM_ADMIN |
| `POST /api/documents/letters/review/{id}/generate` (`{version, generator: TEMPLATE or AI}`), returns 202 | HR_MANAGER, SYSTEM_ADMIN, not the owner |
| `POST /api/documents/letters/review/{id}/drafts/{draftId}/edit` (`{version, body}`) | the same |
| `POST /api/documents/letters/review/{id}/drafts/{draftId}/approve` (`{version}`) | the same |

### New dependency

`com.anthropic:anthropic-java` 3.27.0 (MIT), document-service only. It brings OkHttp 4.12,
Kotlin stdlib 2.2 and Jackson 2.21 at runtime. Jackson 2 sits beside Spring Boot 4's Jackson 3
(different packages, `com.fasterxml` and `tools.jackson`) and is used only inside the SDK. Spring
MVC keeps using Jackson 3. No API of the service changes for existing clients; the new endpoints
are additive.

## Issuing letters (item 47)

HR turns the approved draft into a PDF, checks it, and issues it. The employee then downloads the
issued PDF. The PDF is not digitally signed, and says so in its footer; signing would need a
separate implementation.

### Flow

1. **Prepare PDF** (`POST /review/{id}/pdf`, `{version, draftId}`). Only the approved draft that
   is also the newest one can be prepared. This queues a durable render job in `letter_render`
   with a fixed object key. Repeating the action for the same draft returns the existing render
   (a partial unique index allows one queued, running or successful render per draft). The
   request's status does not change.
2. **Render worker.** It renders the PDF and writes it create-only (`If-None-Match: *`). It then
   reads the stored object back, parses it and checks that every page carries the letter's
   reference and draft version. Only then does it record the SHA-256, size, page count and
   `generated_at`.
   - Each attempt is bounded by `timeout`. Failures are retried with backoff up to
     `max-attempts`, then the render fails and HR can prepare it again.
   - A worker that stopped is taken over when its lease expires.
   - A retry finds the object an earlier attempt stored (the write is refused), verifies it and
     keeps it. Stored PDFs are never replaced.
3. **Preview** (`GET /review/{id}/pdf/{renderId}/preview`). HR gets a short-lived signed URL to
   the stored PDF.
4. **Issue** (`POST /review/{id}/issue`, `{version, renderId}`). In one transaction:
   - the request must be DRAFT_READY at that version, and the render must be finished and of the
     draft that is still approved and newest;
   - the stored object is read again, and its hash, size, PDF structure, page count and reference
     must match;
   - then the document is registered (category `EMPLOYMENT_LETTER`, so it also appears under My
     documents), the immutable `letter_issue` row is written, the request moves to ISSUED (with
     `issue_id`), history is recorded and `document.letter.issued` is published through the
     outbox.

   If storage is down the result is 503; a failed check gives 409. In both cases nothing changes.
   Two concurrent issue clicks give one 200 and one 409.

Editing or regenerating a draft clears its approval (item 46). A PDF of an older draft therefore
can never be issued; it stays stored but unused. ISSUED is final: the draft workflow refuses any
change afterwards, and `letter_issue` and finished `letter_render` rows are immutable by trigger.
HR cannot prepare, preview or issue their own request.

The owner and HR read the issued version with `GET /letters/{id}/issued` and download it with
`GET /letters/{id}/issued/download`. The download goes through the document service's own checks
and audit (`DOWNLOAD_URL`). Anyone else gets 404, as for a missing letter.

Object keys are `documents/<owner>/letters/<requestId>/<renderId>/<file>.pdf` in the private
`ems-documents` bucket. They are never returned to clients.

### Renderer and layout

- **Renderer.** `io.github.openhtmltopdf:openhtmltopdf-pdfbox` 1.4.1, the maintained fork of
  Open HTML to PDF (released December 2026). It is LGPL-2.1-or-later and used unmodified as a
  library. It renders HTML/CSS to PDF in pure Java on Apache PDFBox 3.0.8 (Apache-2.0); it also
  brings `fontbox`, `xmpbox`, `pdfbox-io`, `de.rototor.pdfbox:graphics2d` 3.0.1 (Apache-2.0) and
  `commons-logging` 1.3.6, which Spring Framework 7 also uses. It needs no browser, native
  binaries or network.
- **Alternatives considered.** Flying Saucer (also LGPL, uses OpenPDF) would also work. iText
  pdfHTML is AGPL or commercial, so it was not used.
- **Layout.** A server-owned, versioned file, `letters/pdf/letter-v1.xhtml`; renders record
  `layout_version`. A future layout is a new file and number, and existing PDFs stay as they were.
  It has an A4 page, an optional letterhead (`organisation-name`), the approved draft text as
  paragraphs (blank lines separate paragraphs; single line breaks are kept), and a footer on every
  page: reference, draft version, the date it was prepared, "Not digitally signed" and "Page X of
  Y". `{{letter.date}}` becomes the date the PDF is prepared, in `zone`.
- **Escaping and no fetching.** All text is escaped and placed through one-pass token
  substitution, so letter content cannot add markup, styles, links or images. The renderer has no
  base URI, a URI resolver that resolves nothing, and access control that refuses every external
  resource before and after resolution. A test checks that a letter containing image, stylesheet
  and `@import` URLs pointing at a local server makes no request.
- **Fonts.** DejaVu Sans regular and bold are bundled (`letters/fonts`, Bitstream Vera licence
  with public-domain DejaVu changes, `LICENSE-DejaVu.txt`) and embedded as subsets. Text is
  checked before rendering: it must be Latin, Greek or Cyrillic (plus common punctuation and
  symbols) and covered by the font. Otherwise "Prepare PDF" is refused with the code points, rather
  than printing blank boxes. Scripts that need shaping, such as Sinhala, Tamil and Arabic, and CJK
  are refused for now; supporting them needs a shaping-capable renderer and more fonts.

### Configuration

`ems.letters.render.*` (environment variables in brackets): `worker-enabled`
(`LETTER_RENDER_WORKER_ENABLED`, `true`), `poll-interval` (`2s`), `lease` (`2m`), `timeout` (`45s`,
must be shorter than `lease`), `max-attempts` (`3`), `retry-backoff` (`15s`, multiplied by the
attempt number), `organisation-name` (`LETTER_ORGANISATION_NAME`, empty = no letterhead), `zone`
(`LETTER_ZONE`, empty = the server's zone), `preview-url-ttl` (`5m`, at most `15m`). Issued
downloads use `ems.documents.download-url-ttl`.

Storage must be enabled (`ems.storage.*`). The PDF is written with the S3 client from ems-common's
storage auto-configuration, and signed URLs come from its `StorageService`. ems-common itself is
unchanged.

### API

| Method and path | Who |
| --- | --- |
| `GET /api/documents/letters/review/{id}/pdf` (renders, issuable render, issued version) | HR_MANAGER, SYSTEM_ADMIN |
| `POST /api/documents/letters/review/{id}/pdf` (`{version, draftId}`), returns 202 | the same, not the owner |
| `GET /api/documents/letters/review/{id}/pdf/{renderId}/preview` | the same, not the owner |
| `POST /api/documents/letters/review/{id}/issue` (`{version, renderId}`) | the same, not the owner |
| `GET /api/documents/letters/{id}/issued` | Owner, HR_MANAGER, SYSTEM_ADMIN; others 404 |
| `GET /api/documents/letters/{id}/issued/download` | the same |

## Frontend

Frontend changes (in the ems-frontend repository):
- "My documents" is at `/documents`: a list with a category filter, status badges, pagination, and
  empty and error states.
- `/documents/{id}` shows the detail and retention information.
- Download requests a fresh signed URL each time, which is shown with its expiry time.
- A missing document and another user's document both show the same "Document not found".
- The navigation item is visible to all roles, and the route is added to the `proxy.ts` matcher.
- Letters (item 45):
  - `/letters` has the request form and the employee's request tracker, with explanations of
    each status, including the ones that wait for later generation;
  - `/letters/{id}` shows the detail, the facts snapshot with missing facts flagged, the history,
    and cancel or HR approve and reject;
  - `/letters/review` is the HR queue. It is checked on the server through `permissions`, and the
    API enforces the same rule on every call.
- Letter drafts (item 46), on `/letters/{id}` for HR (not on their own request):
  - "Generate from template" is always offered; "Generate AI-assisted draft" is shown with what it
    sends outside, or as not configured;
  - generation status polls while a job is queued or running, with attempts and the last error;
  - an editable preview saves edits as new versions, and an "Approve draft" control asks for
    confirmation that approving does not issue the letter;
  - AI-assisted drafts and edits of them carry an "AI-assisted draft" label, the model and the
    template version; earlier versions stay readable.
- Issuing (item 47), on `/letters/{id}`:
  - HR (not on their own request), once the newest draft is approved: "Prepare PDF of draft vN",
    the render status (polled while it runs), then the PDF's page count, size, template and layout
    version and hash, "Preview PDF" and "Issue letter" with a confirmation;
  - the owner and HR, once issued: an "Issued letter" section with the issued draft version, the
    date, file details and hash, a "Download PDF" button and a note that it is not digitally
    signed;
  - draft and issued statuses stay distinct ("Draft ready for HR" is not the final letter).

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

Letters (item 45):

```bash
TESTCONTAINERS_RYUK_DISABLED=true mvn -B -pl ems-common,api-gateway,document-service,notification-service -am verify
```

- `LetterIntegrationTest` checks that:
  - submit and approve persist the snapshot, history and events;
  - a rejection requires a reason;
  - another employee gets 404 on every per-id route;
  - a repeated or contradictory review gets 409, and 5 concurrent approve/reject races each
    record one decision;
  - missing facts are flagged, approval is refused, and client-sent facts are ignored;
  - cancel works;
  - templates are versioned, validated and immutable.
- `LetterNoticeTest` checks the notification templates.
- `LetterBrowserFixtureTest` is opt-in (`LETTER_BROWSER_FIXTURE=true`; add
  `LETTER_BROWSER_AI=true` for a local stub of the AI provider).

Letter drafts (item 46), in the same document-service run:

- `LetterGenerationIntegrationTest` uses the real SDK client against a local stub of the Messages
  API, so no external API is called. It checks that:
  - the template generator drafts from fixture facts with no external call;
  - 4 concurrent and 2 later repeated "generate" actions create one job;
  - a provider timeout retries, then fails the request, and the template generator still works
    afterwards;
  - an expired lease is taken over after a simulated restart, a job with no attempts left fails as
    `worker_lost`, and a stale worker changes nothing;
  - an answer with invented facts (year, salary, "Senior Engineer") fails validation and stores no
    draft;
  - the provider receives no employee facts, and the key appears in no client payload or log;
  - HR edits create immutable versions, an edit that drops an approved fact is refused, and
    approval is explicit and never issues the letter;
  - HR cannot draft their own request.

Letter issue (item 47), in the same document-service and notification-service run:

- `LetterPdfRendererTest` renders a 5-page fixture. It has a long hyphenated name in Latin, Greek
  and Cyrillic, an unbroken 160-character word, Vietnamese, Czech, Turkish, currency symbols and
  typographic quotes, markup-like text, and 40 paragraphs with line breaks. It writes
  `target/letter-pdf-fixture/letter.pdf` and a PNG per page for visual inspection. It checks:
  - the embedded fonts (only DejaVu Sans), the footer on every page and the escaped markup;
  - that nothing is fetched from a local probe server;
  - that Sinhala, Arabic and CJK are refused, as are leftover placeholders;
  - that verification rejects another letter's PDF or bytes that are not a PDF.
- `LetterIssueIntegrationTest` uses PostgreSQL and MinIO. It checks:
  - preparing twice gives one render, and preparing does not change the status;
  - the preview URL returns the recorded bytes;
  - two concurrent issue clicks give exactly one issued version and one document;
  - owner and HR downloads return the same bytes; another employee gets 404, and the review
    routes are 403 for employees;
  - the event payload carries no purpose, recipient or name;
  - after an edit, the older PDF cannot be issued, and the new draft's PDF is issued;
  - storage down on every attempt retries, then fails, leaving DRAFT_READY;
  - storage down at issue gives 503, and a tampered stored object fails verification; nothing is
    issued in either case;
  - a retry after a write keeps the first object;
  - a worker that died is taken over after its lease, with one object;
  - Sinhala text is refused before rendering;
  - HR cannot issue or preview their own request.
- `LetterNoticeTest` covers the `document.letter.issued` notice.

Prerequisites not exercised here:
- the PDFs in other PDF readers (only PDFBox rendering and the browser's built-in viewer were
  checked);
- a real call to the AI provider (needs an API key; the adapter was exercised only against the
  local stub);
- a real deployment;
- the Docker image build;
- the production retention job against live data;
- the end-to-end bootstrap against running identity and employee services.
