# 0007. Build once, promote by digest, release by tag with approval

- Status: Accepted
- Date: items 57–59

## Context

Two repositories (backend, frontend) and 12 images must reach development, staging and
production consistently. A release must be reproducible, approved, reversible, and must never
pick up "whatever is newest".

## Decision

- **Build once.** CI builds and scans images on development. Each is identified by digest and
  the commit it was built from ([cd.md](../cd.md)).
- **One release manifest** (`ems.release/v1`) names the backend commit, the frontend commit and
  all 12 digests. Its id is `<backend sha12>-<frontend sha12>`. Staging and production deploy
  exactly the manifest's digests; nothing resolves a branch or `latest`.
- **Promotion.** development → staging (workflow *Promote to staging*, then the full browser suite,
  then a promotion record) → reviewed PRs `staging → main` in both repositories → *Release
  candidate* → a release manager pushes the tag `release-<id>` in ems-backend → *Production*,
  which needs a required reviewer ([release-runbook.md](../release-runbook.md)).
- **Schema changes** are expand then contract, so the previous release can run against the new
  schema; contract migrations are marked and held back until no release needs the old shape.
- **Rollback** redeploys the previous manifest (`deploy.sh --rollback`) with no migrations; the
  plan checks schema compatibility first
  ([release-runbook.md, Rollback](../release-runbook.md#5-rollback)).
- **Human-readable versions** (such as v0.7.0) name a release in its release record
  ([releases](../releases/README.md)); the tag and the manifest identify it.

## Consequences

- Production runs bytes that staging tested; a rollback is a redeploy of known digests.
- A frontend change always travels through development and staging with a backend commit, even
  when the backend did not change.
- Placeholders (hosts, endpoints, sealed secrets) must be filled per environment before a real
  deploy can succeed; until then the workflows verify and plan only
  ([release-runbook.md, Still placeholders](../release-runbook.md#still-placeholders-item-53)).
- The flow has been rehearsed end to end on a local kind cluster, not yet on GKE
  ([release-runbook.md, Rehearsal](../release-runbook.md#8-rehearsal)).

## Alternatives considered

- **Rebuild per environment:** not reproducible; rejected.
- **Semantic-version tags on each repository:** do not identify the pair of commits that was
  tested together; kept as names only.
