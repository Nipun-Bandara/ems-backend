# Continuous delivery: build once, deploy development

Every merge into `development`, in either repository, produces a **release manifest**: both
repositories' commit SHAs, every deployable image by digest with the SHA it was built from, the
Flyway schema versions and the evidence it was built and tested with. That manifest, and only
that manifest, is deployed to development. Staging and production later promote the same
digests: no image is ever built twice.

| Piece | Where |
|---|---|
| Image map (what is deployable, where it comes from, rollout order) | `deploy/release/images.yaml` |
| Plan, manifest, render, pairing | `deploy/release/release.py` |
| Build, test, scan, publish | `deploy/release/build.sh` |
| Deploy one manifest | `deploy/release/deploy.sh` |
| Smoke test | `deploy/release/smoke.py` |
| Deployer permissions | `deploy/release/rbac/deployer.yaml` |
| Scan baseline | `deploy/release/trivy-baseline.yaml` |
| Workflow | `.github/workflows/release.yml` (and ems-frontend's) |
| Local rehearsal | `deploy/release/verify/verify.sh` |

## The flow

```
ems-frontend merge ── image job: lint, typecheck, docker build, scan, push ghcr.io/nipun-bandara/ems/ems-frontend
        │                         (sha-<SHA> and development tags, digest read back from the push)
        └── release job: starts ems-backend's Release workflow with that frontend SHA and digest
ems-backend merge ─┐
                   ▼
Release workflow (ems-backend, one run at a time)
  plan       which backend images changed; which frontend image; is this a paired change?
  build      mvn verify (changed modules + ems-common) → docker build → Trivy → push, all or nothing
  contracts  ContractCatalogTest + the frontend's contracts:check, for exactly this pair of SHAs
  manifest   release-manifest.json (artifact, 90 days; job summary)
  deploy     environment "development": Workload Identity Federation → GKE → deploy.sh
```

### Which images a merge rebuilds

For each backend image, `release.py plan` reads the source revision label of the image last
published from development (tag `development`) and rebuilds it only if one of its inputs changed
since: its module directory, every shared module its `pom.xml` depends on (`ems-common`, so an
ems-common change rebuilds all eleven services), or the reactor build files (`pom.xml`, `.mvn/`,
`mvnw`). Everything else, documentation and workflow changes included, rebuilds nothing. An image
whose published revision is not in this branch's history (built from a commit that was never
merged) is rebuilt. Unchanged images are **carried over** into the manifest, and only after
checking that their recorded source has exactly this commit's inputs.

Comparing with the last *published* image, not with the previous commit, means a failed run is
not forgotten: the next merge rebuilds whatever that run did not publish.

### Gates: nothing is published or deployed past a failure

| Gate | Fails when | What you see |
|---|---|---|
| Tests | `mvn verify -pl <changed> -am` fails (Spotless included) | failing test names in the log and job summary; nothing pushed |
| Scan | Trivy 0.77.0 finds a fixable HIGH or CRITICAL vulnerability not in the baseline | package, installed and fixed version per finding; nothing pushed |
| Contracts | the backend's contract catalogue or the frontend's generated types disagree | the check's output; no manifest |
| Pairing | a paired PR is not merged, or the frontend image predates it | a "Release held" notice; no manifest (not an error) |
| Preflight | a deploy prerequisite is missing (`deploy/secrets/preflight.py development`) | the MISSING/FAIL lines; nothing changed |
| Migrations | a migration Job fails | the Job's error (the failing statement); no Deployment changed |
| Rollout | a wave is not Ready within 10 minutes | the failing pods' status, events and logs; the live release is re-applied |
| Smoke | any smoke check fails | the FAIL lines; the live release is re-applied |

Images are pushed only after **every** image of the run passed its scan, so a run never
publishes half a release.

### The scan baseline

`deploy/release/trivy-baseline.yaml` accepts specific findings, by vulnerability and package URL,
until a date (**2027-01-26**). Any other finding fails at once; the accepted ones fail after that
date. It is meant only for a fix that exists upstream but has not reached the base image yet, with
the reason recorded in the file. Fix by upgrading the base image or dependency, never by extending
the date without a reason.

Today it holds two: Ubuntu's fixed `login`/`passwd` (CVE-2026-150246) are not yet in the newest
eclipse-temurin image. Everything else found when the gate was introduced (32 backend, 102 frontend
findings) was fixed by upgrading: Spring Boot 4.0.11 (Tomcat 11.0.30, Jackson 2.21.9 / 3.1.9),
amqp-client 5.37.1, eclipse-temurin 21.0.13.1_2, and on the frontend Next.js 16.4.6, axios 1.23,
node 24.24.0 and no package managers in the runtime image. The frontend has no baseline; the
workflow uses `.github/trivy-baseline.yaml` there only if one is added.

Regenerate a baseline only from real scan reports:

```bash
deploy/release/release.py baseline REPORT.json... --expires YYYY-MM-DD --out deploy/release/trivy-baseline.yaml
```

## The release manifest

```json
{
  "schema": "ems.release/v1",
  "release": "<backend sha 12>-<frontend sha 12>",
  "backend":  {"repository": "Nipun-Bandara/ems-backend",  "sha": "<40 hex>"},
  "frontend": {"repository": "Nipun-Bandara/ems-frontend", "sha": "<40 hex>"},
  "pairing":  {"status": "unpaired | paired", "branch": "...", "tested": {"backend": "...", "frontend": "..."}},
  "images": {
    "identity-service": {"image": "ghcr.io/nipun-bandara/ems/identity-service@sha256:...", "digest": "sha256:...",
                         "built": "this release | carried over | frontend release",
                         "source": {"repository": "...", "sha": "..."}},
    "...": "all 12 images"
  },
  "schemas":  {"identity-service": {"flyway": "8", "migrations": 8}, "...": "every migrating service"},
  "evidence": {"tests": {...}, "scans": {...}, "contracts": {"backend": "...", "frontend": "...", "result": "passed"}}
}
```

`release.py validate` refuses a manifest that names an image by tag, misses one of the twelve, or
whose frontend image comes from another SHA than `frontend.sha`. The manifest is kept as the
workflow artifact `release-manifest` (90 days), and the deployed one, with the one before it, in
ConfigMap `ems-release` (`current.json`, `previous.json`) in the environment's namespace.

### Paired changes

A change that needs both repositories uses the same branch name in both. The frontend's PR CI
already runs its end-to-end suite against the backend branch of that name, so the two PR heads
are the combination that was tested together. At release time `release.py pair` looks up the PR
that produced the merge, and the same-named PR in the other repository:

- no such PR: **unpaired**, released with the newest image of the other side;
- the other PR is merged and the other side's image contains that merge: **paired**, and the
  manifest records both tested heads;
- the other PR is still open, or the other side's newest image predates its merge: **held**. No
  manifest is written, so nothing combines the change with an untested build of the other side.
  The other repository's own release completes the pair when it merges.

The contracts job then checks exactly the pair being released: this backend's contracts against
the frontend at the manifest's frontend SHA.

## Deploying (deploy.sh)

`deploy/release/deploy.sh MANIFEST` targets kubectl's current context:

1. **manifest**: validate.
2. **render**: the development overlay with every image pinned to the manifest's digest
   (`release.py render`); `validate.py --deployable` must pass.
3. **lock**: ConfigMap `ems-deploy-lock` in the namespace; a second deploy is refused and names
   the holder. The workflow also runs one release at a time (concurrency group
   `release-development`; GitHub keeps only the newest waiting run, which is safe because it
   releases the newest development of both repositories). A run that dies without its trap leaves
   the lock: delete it once that run is confirmed gone.
4. **preflight**: applies `deploy/secrets/development` (Sealed Secrets, public key set), runs
   `preflight.py development --context <current>`, and requires the smoke account.
5. **migrations**: `deploy/database/migrate.sh` runs one Job per migrating service whose image
   changes, with the new image, before anything rolls (docs/postgres.md).
6. **rollout**, in three waves: domain services, then `api-gateway`, then `ems-frontend`. While a
   wave rolls, later waves keep their live images, so the gateway never routes to services that
   are not Ready yet and the frontend never calls an API the gateway does not have. Only
   Deployments whose pod template changed restart; the rest are untouched.
7. **smoke** (`smoke.py`): every Deployment runs the manifest's image and every Ready pod runs
   exactly its digest; then the real browser path through the frontend's BFF: `/healthz`, an
   anonymous `/api/auth/me` is 401, a wrong login reaches identity, is refused (400 or 401) and sets no cookie, then with the smoke
   account: login sets `access_token` and `refresh_token` cookies that are Secure, HttpOnly,
   SameSite=Lax and Path=/; `/me` answers for that account; refresh rotates the refresh cookie;
   logout clears both; the spent refresh token is refused.
8. **record**: `ems-release` gets the new `current.json`; the old current becomes `previous.json`.

A failure in 6 or 7 re-applies the release that was live when the deploy started and waits for
it to be Ready. Failures before 6 change nothing.

**Rollback** to the previous healthy release: `deploy/release/deploy.sh --rollback` (same
prerequisites). It redeploys `previous.json` without migrations: Flyway runs forward only, so
every migration must keep the previous release working (expand, then contract: docs/postgres.md).

## Access to the development cluster (GKE, Workload Identity Federation)

No cluster credential is stored in GitHub. The deploy job asks GitHub for an OIDC token, exchanges
it through Workload Identity Federation for a short-lived token of the Google service account
`ems-deployer@<project>.iam.gserviceaccount.com`, and fetches GKE credentials with it. The token
lives about an hour.

One-time setup (an administrator; names are examples):

```bash
gcloud iam workload-identity-pools create github --location=global
gcloud iam workload-identity-pools providers create-oidc ems --location=global --workload-identity-pool=github \
  --issuer-uri=https://token.actions.githubusercontent.com \
  --attribute-mapping=google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.environment=assertion.environment \
  --attribute-condition="assertion.repository == 'Nipun-Bandara/ems-backend' && assertion.environment == 'development'"
gcloud iam service-accounts create ems-deployer
gcloud iam service-accounts add-iam-policy-binding ems-deployer@<project>.iam.gserviceaccount.com \
  --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/projects/<number>/locations/global/workloadIdentityPools/github/attribute.environment/development"
gcloud projects add-iam-policy-binding <project> --role=roles/container.clusterViewer \
  --member=serviceAccount:ems-deployer@<project>.iam.gserviceaccount.com
```

`roles/container.clusterViewer` only lets it fetch the cluster's endpoint; what it may do inside
the cluster is Kubernetes RBAC, applied once with the environment's guardrails:

```bash
kubectl kustomize deploy/k8s/overlays/development | deploy/release/release.py objects --admin - | kubectl apply -f -
sed "s/GCP_PROJECT/<project>/" deploy/release/rbac/deployer.yaml | kubectl apply -f -
```

The deployer may manage workloads, Services, ConfigMaps, network policies, Gateway routes,
migration Jobs and SealedSecrets in the development namespaces, and read their Secrets (which
creating pods there allows anyway). It cannot create namespaces, change quotas or limit ranges,
grant RBAC, or touch any other environment. The provider condition admits only jobs of this
repository running in the `development` environment, whose protection rules allow deployments
from the `development` branch only.

### GitHub settings

| Where | Name | What |
|---|---|---|
| ems-backend, environment `development` (deployment branches: `development`) | variables `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_DEPLOYER_SERVICE_ACCOUNT`, `GCP_PROJECT`, `GKE_CLUSTER`, `GKE_LOCATION` | cluster access above |
| | secrets `EMS_SMOKE_EMAIL`, `EMS_SMOKE_PASSWORD` | the smoke account (below) |
| | variable `EMS_SMOKE_BOOTSTRAP` | `true` only for the first deploy into an empty environment; remove afterwards |
| ems-frontend | variable `EMS_RELEASE_APP_ID`, secret `EMS_RELEASE_APP_PRIVATE_KEY` | a GitHub App installed on ems-backend only, with Actions: write; the frontend mints a one-hour token from it to start the backend's Release |
| GHCR | packages `ems/*` | public (the repositories are), so the cluster pulls without a pull secret. If they are made private, grant ems-backend read access to `ems/ems-frontend` and add an image pull secret |

The deploy job names every missing variable or secret and stops before touching the cluster.

### The smoke account

A normal, verified EMS account with no special role, used only by the smoke test and only in
development. It cannot exist before the first release. So, once: deploy with
`EMS_SMOKE_BOOTSTRAP=true` (the anonymous smoke checks still run), register and verify the account
through the deployed frontend, store it as the two environment secrets, and remove the variable.
`deploy.sh` accepts the bootstrap only while no release is recorded.

## Rehearsing locally

```bash
deploy/release/verify/verify.sh [--keep]
```

It runs both workflows' own step scripts (extracted from the YAML) on scratch clones of the two
repositories, publishes to a throwaway registry on `localhost:5001` standing in for GHCR, and
deploys to a kind cluster standing in for development, as a ServiceAccount bound by
`rbac/deployer.yaml`. It checks the plan rules, two releases, a failing test, a failing scan, a
failing migration, a failing rollout with automatic restore, `--rollback`, the lock, the pairing
rule and the smoke test. Needs Docker, kind, kubectl, Maven, Python 3 with PyYAML, both
checkouts, and the pinned images listed in its header.

What it cannot exercise: GitHub itself (triggers, concurrency, environments, artifacts, the
GitHub App token, the job `if:` conditions), GHCR, Workload Identity Federation and GKE, and the
real development preflight passing (this cluster has no Sealed Secrets controller and the
committed development endpoints are still placeholders, which the preflight reports).
