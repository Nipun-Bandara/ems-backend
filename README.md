# ems-backend

Spring Boot microservices behind a Spring Cloud Gateway: identity, org, employee, leave,
timesheet, claim, recruitment, engagement, document and notification. The Maven aggregator at the
repo root builds every module. The frontend lives in
[ems-frontend](https://github.com/Nipun-Bandara/ems-frontend).

## Documentation

- **[Getting started](docs/getting-started.md)**: clone, run locally, and walk through sign-in
  and the leave demo.
- [Architecture](docs/architecture/README.md) (services, ports, routes, the trust boundary,
  events) and [flows](docs/architecture/flows.md).
- [Decisions](docs/adr/README.md) and [limitations](docs/limitations.md).
- [Operations handbook](docs/operations.md): restore, parked-message replay, rollback, rotation,
  dependencies.
- [Test matrix](docs/test-matrix.md), [releases](docs/releases/README.md), and
  [everything else](docs/README.md).

The gateway is the only place a token is verified. It replaces the `Authorization` header with
`X-User-Id` and `X-User-Roles`, and services trust those headers, so services must never be
reachable except through the gateway ([ADR 0002](docs/adr/0002-gateway-headers-private-network.md)).

## CI and PR titles

See [CI checks and PR title examples](docs/ci.md) before merging into development.
