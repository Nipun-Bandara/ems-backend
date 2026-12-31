# 0002. The gateway verifies tokens; services trust gateway headers on a private network

- Status: Accepted
- Date: gateway and RS256/JWKS before item 27; network policies with the Kubernetes base and overlays (items 52–53)

## Context

Every service needs the caller's id and roles. Verifying a JWT in every service means every
service needs key distribution, clock handling and the same security bugs fixed ten times.
Browsers must not hold tokens that script can read.

## Decision

- **identity-service** signs access tokens with RS256 and publishes the public keys at
  `/.well-known/jwks.json`. Keys rotate with an overlap
  ([secrets.md, Rotating the signing key](../secrets.md#rotating-the-signing-key)).
- **api-gateway** is the only component that verifies a token. It replaces the `Authorization`
  header with `X-User-Id` and `X-User-Roles`, always overwriting any such header the client sent,
  and strips them on public routes. It also owns CORS and the per-client rate limit.
- **Domain services** authenticate on those headers alone (`GatewayAuthenticationFilter`) and
  enforce roles and ownership themselves (method security, owner checks).
- **The network makes this safe.** Network policies admit traffic to a service's HTTP port from
  the gateway only, and to the gateway from the frontend only; management ports from the
  monitoring namespace only ([deployment.md, Network policy](../deployment.md#network-policy)).
- **The browser holds no token.** The frontend's BFF keeps access and refresh tokens in HttpOnly,
  Secure cookies and adds the bearer header server-side.

## Consequences

- One place to audit token handling; services stay simple and fast (no token parse, no lookup).
- **The headers are only as trustworthy as the network.** Anything that can reach a service port
  directly can impersonate any user. Running a service outside these policies, or exposing a
  service port, is a security incident. Locally, services listen on localhost only by convention.
- A role change takes effect at the user's next refresh (tokens carry roles).
- The rate limiter keys on the first `X-Forwarded-For` address. Behind the BFF and the load
  balancer, each browser must keep its own address, or all users share one budget. The BFF's
  catch-all proxy forwards it; its auth routes do not yet
  ([limitations](../limitations.md#security-gaps-to-close-before-public-exposure)), and no hosted
  environment has verified it ([performance.md](../performance.md#clients-and-rate-limits)).

## Alternatives considered

- **Every service validates the JWT** (resource server). Defence in depth, but ten copies of key
  handling; can be added later without changing the gateway.
- **mTLS or a service mesh** between gateway and services. Stronger than network policy alone;
  deferred as operational weight this deployment does not yet carry ([limitations](../limitations.md)).
