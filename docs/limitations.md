# Limitations and deferred work

What EMS does not do, or has not proven, at v0.7.0. Each item names where it is tracked in more
detail. "Deferred" means a deliberate scope decision; "gap" means something that should be fixed
before production traffic.

## Not yet exercised outside a laptop

| Area | Status | Detail |
|---|---|---|
| Hosted environments | **gap** | Staging and production overlays still contain `*.invalid` hosts, endpoints, egress CIDRs and sealed secrets. `validate.py --deployable` and the release preflight refuse them, so no real deploy can succeed until an administrator fills them ([release-runbook.md, Still placeholders](release-runbook.md#still-placeholders-item-53)). |
| GKE, Workload Identity, GHCR, GitHub environments, a real sealed-secrets controller | not exercised | The whole release flow was rehearsed on a local kind cluster, with the GitHub side covered by offline tests against an API stub ([release-runbook.md, Rehearsal](release-runbook.md#8-rehearsal)). |
| Database restore against real object storage | not exercised | Point-in-time restore was demonstrated on kind with MinIO as the backup store ([operations.md, Backups](operations.md#backups-configured-versus-demonstrated)). |
| Capacity | not established | 25 concurrent users on one laptop met every budget with large headroom; that is all it shows. A step-up run on staging-sized infrastructure is the next step ([performance.md](performance.md#results)). |
| Production topology | partly | 3 PostgreSQL instances with synchronous replication and required anti-affinity were validated structurally only ([postgres.md](postgres.md#not-exercised-locally)). |

## Security gaps to close before public exposure

- **Login reveals whether an account exists.** An unknown e-mail answers differently from a wrong
  password ([deployment.md, Known limitations](deployment.md#known-limitations-and-follow-ups)).
- **The BFF's auth routes do not forward `X-Forwarded-For`**, so all users' logins, registrations
  and refreshes share one 50-a-minute rate-limit bucket per frontend pod
  (same section). The catch-all proxy does forward it.
- **Service-to-service trust is network policy only.** There is no mTLS or per-service token
  between the gateway and services ([ADR 0002](adr/0002-gateway-headers-private-network.md)).
- **Redis has no authentication** configured by the application; it must stay on the private
  network ([deploy/k8s/README.md](../deploy/k8s/README.md)).
- **The frontend's page guard misses four sections.** `proxy.ts` in ems-frontend lists the
  protected routes, and `/leave-management`, `/timesheets`, `/claims` and `/attendance` are not in
  it. Without a session those pages render their shell and then fail their API calls with 401; no
  data is exposed, because the gateway and services enforce access. Add them to the matcher.
- **Uploaded files are checked by metadata, not content:** no image decoding, no malware scan
  ([ADR 0005](adr/0005-direct-object-uploads.md)).

## Data protection gaps

- **Object storage has no backup or versioning configured.** Avatars, receipts, CVs and issued
  letter PDFs live only in their buckets. The database rows that reference them are backed up;
  the objects are not. Configure bucket versioning or replication with the storage provider.
- **Redis is not backed up.** Losing it signs everyone out (refresh tokens) and resets rate limits;
  no business data is lost.
- **No retention policy** for read notifications, abandoned uploads, or outbox and
  `processed_event` rows; tables and buckets grow until a cleanup job or lifecycle rule exists
  ([notifications.md](notifications.md#not-covered--external-prerequisites), [file-storage.md](file-storage.md)).

## Delivery semantics (by design)

- **E-mail is at least once.** A crash after the SMTP relay accepted a message resends it; the
  stable `Message-ID` lets a relay deduplicate ([flows](architecture/flows.md)).
- **Projections lag their owners** by the event delay, and longer during a broker outage
  ([flows, Read-model freshness](architecture/flows.md#read-model-freshness)).
- **The outbox remembers outage-held rows in memory.** After a restart during an outage those rows
  wait out their own backoff (up to 5 minutes) instead of being released at once
  ([resilience.md](resilience.md)).
- **No live push.** The frontend polls notifications; there is no WebSocket or SSE, and no
  per-user notification preferences.

## Deferred functional scope

### Recruitment (items 36–38)

Implemented: the recruitment service, internal **vacancies** (HR creates and publishes; employees
browse) and **employee referrals** with CV attachments and HR review, with their frontend pages
(`vacancies`, `vacancy-management`, `referrals`, `referral-review`).

Deliberately **not** built ([recruitment.md](recruitment.md)):

- a public applicant portal (only employees can refer; external candidates cannot apply);
- interview scheduling and feedback;
- candidate ranking, scoring or pipeline stages beyond the referral status;
- offers and onboarding hand-off into identity/employee.

### Elsewhere

- **AI letter drafting is off** in every overlay and has no egress rule to the provider; enabling
  it is a configuration and network change ([ADR 0006](adr/0006-ai-drafts-human-review.md)).
- **The absence calendar is local to leave-service.** There is no calendar integration; the
  saga's step ids are ready to fence one ([leave.md](leave.md#persisted-orchestrator-and-compensation)).
- **E-mail address changes** have no upstream lifecycle event; notification recipients only
  change through a newer `user.verified` snapshot ([leave.md](leave.md#independent-email-delivery-and-prerequisites)).
- **No bulk event replay API** in identity; existing users reach a new consumer through the
  reconciliation and snapshot procedures documented per service.
- **No task domain**, so the dashboard has no task widget ([dashboard.md](dashboard.md#not-covered--limits)).
- **cert-manager is not installed** by the overlays; only the TLS Secret reference is fixed.

## Local development quirks

- The development compose file uses `mailhog/mailhog:latest` (the other test stacks pin
  `v1.0.1`).
- Services run as separate processes; there is no single command that starts all eleven for
  development. The browser-test stack (`npm run e2e:up` in ems-frontend) is the one-command way
  to run everything ([getting-started.md](getting-started.md)).
