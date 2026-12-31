# 0004. The dashboard is an event-fed projection with explicit freshness

- Status: Accepted
- Date: item 42

## Context

The home dashboard shows a user's leave, timesheets, claims, reviews, vacancies, events and goals:
data owned by five services. Calling them all on every page load would couple the page's
availability and latency to all five, and services do not call each other
([0001](0001-service-boundaries.md)).

## Decision

- engagement-service keeps a **read model** of every card, built from the owners' lifecycle
  events. The dashboard endpoint reads only that, in one REPEATABLE READ transaction.
- **Freshness is part of the response.** Each source reports `FRESH`, `STALE` (no event or 60 s
  heartbeat for 3 min), `REBUILDING` or `UNINITIALIZED`, with timestamps. A silent producer is
  never shown as zero; an uninitialised source is `null`, never an empty card.
- **Bootstrap and rebuild by replay.** engagement requests a rebuild; each producer pages its
  current state (200 per page) as `dashboard.snapshot` messages through its outbox; engagement
  reconciles removals when a source is done. One rebuild at a time; resumable from a cursor
  ([dashboard.md](../dashboard.md#bootstrap-and-rebuild-protocol)).

## Consequences

- The dashboard answers in about 13 ms p50 at 25 users and stays up when a producer is down,
  showing its last known values flagged stale.
- The cards lag the owners by the event delay (seconds normally).
- Each producer carries a feed (`DashboardFeed`) and must keep the snapshot and lifecycle
  payloads in step; schema changes go through the event contract checks.

## Alternatives considered

- **API composition** (the frontend or a BFF calls five services). Always fresh, but the slowest
  or least available service sets the page's latency and availability.
- **A shared reporting database.** Breaks the one-database-per-service rule.
