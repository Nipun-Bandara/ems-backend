# Architecture decision records

Each record states a decision that shapes EMS, why it was taken, and what it costs. They were
written at handover (v0.7.0, 2026-12-31) from the code and the item documents, so "Date" is when
the decision took effect, as far as the repository shows, and "Status" says whether it still
holds. To change a decision, add a new record that supersedes the old one; do not rewrite history.

| # | Decision | Status |
|---|---|---|
| [0001](0001-service-boundaries.md) | One service per business capability, each with its own database | Accepted |
| [0002](0002-gateway-headers-private-network.md) | The gateway verifies tokens; services trust gateway headers on a private network | Accepted |
| [0003](0003-outbox-and-sagas.md) | Transactional outbox, idempotent consumers and persisted sagas | Accepted |
| [0004](0004-dashboard-projection.md) | The dashboard is an event-fed projection with explicit freshness | Accepted |
| [0005](0005-direct-object-uploads.md) | Files go between the browser and object storage directly, by presigned URL | Accepted |
| [0006](0006-ai-drafts-human-review.md) | AI may draft letters; only a human-approved, verified PDF is issued | Accepted |
| [0007](0007-release-strategy.md) | Build once, promote by digest, release by tag with approval | Accepted |

Template for a new record: Context, Decision, Consequences (good and bad), Alternatives
considered, Links.
