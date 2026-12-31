# Production release runbook

How a release that staging verified reaches production, how it is approved, what happens when
it fails, and how to roll back. It continues [docs/cd.md](cd.md) (build once, development,
staging). Nothing here builds an image: production runs the exact digests that development
built and staging tested.

```
development ──Release──▶ manifest ──Promote to staging──▶ staging (browser suite, promotion record)
                                                              │ reviewed PRs staging → main (both repositories)
                                                              ▼
                              Release candidate (main): picks that manifest, prints the tag command
                                                              │ a release manager pushes the annotated tag
                                                              ▼
Production (tag release-*): verify ─▶ plan (read-only) ─▶ ⏸ required reviewer ─▶ deploy ─▶ record
```

## Release identity across both repositories

A release is **one manifest** (`ems.release/v1`, [cd.md](cd.md#the-release-manifest)): the backend
commit, the frontend commit, and all 12 images by digest, each with the commit it was built
from. Its id is `<backend sha 12>-<frontend sha 12>`, and the production tag is
`release-<id>`. The tag lives in ems-backend only, because ems-backend owns the deploy, but it
names both commits:

```
EMS production release 70ccef9d8366-ffc3c70865ba

release: 70ccef9d8366-ffc3c70865ba
candidate-run: 12345678
manifest-sha256: 3f1c…
backend: 70ccef9d83667d79c6c88993851e35a0bff9de05
frontend: ffc3c70865ba19bbbf402cea5324ac78d7484944
```

Nothing in production resolves a branch, a tag like `latest`, or "the newest image" of either
repository. A newer frontend merged to main after the candidate does not change what the tag
deploys: the tag selects the manifest by its sha256, and the manifest names the frontend
digest. To ship the newer frontend, it goes through development and staging like any other
change and becomes a new candidate.

`ems-release` (a ConfigMap in `ems-production`) is the record of what runs there:

| Key | Content |
|---|---|
| `current.json` | the manifest of the release that passed its checks last |
| `previous.json` | the healthy release before it (the default rollback target) |
| `history.json` | the last 10 recorded releases with their full manifests (named rollback targets) |
| `promotion.json` | the production record of `current`: tag, run, actor, approvers and their comments |
| `schema.json` | per service, the highest Flyway version and contract migration ever applied |
| `last-failure.json` | the last failed deploy: release, stage, outcome (restored / halted), run, time |
| `pending.json` | staging only (a deploy awaiting its browser suite) |

## 1. Release candidate

1. Open the PRs `staging → main` in **both** repositories and merge them after review. The order
   does not matter. Each merge starts **Release candidate** (ems-frontend's merge starts
   ems-backend's workflow through the release GitHub App).
2. The workflow takes the newest successful **Promote to staging** run whose promotion record
   says the browser suite passed. It then checks three things:
   - The run's backend commit is on ems-backend's main.
   - The run's frontend commit is on ems-frontend's main.
   - Neither main has newer changes to an image's inputs. Otherwise it would release something
     staging did not test.

   If the second repository has not been merged yet, the run ends with a **No production
   candidate** notice. That is normal: the second merge starts the workflow again and finds the
   candidate.
3. It checks the development provenance again: every digest is in GHCR and was built from the
   named commit. It keeps the candidate (the manifest, the staging promotion record and the
   development source) as the `release-candidate` artifact for 90 days. Its summary shows:
   - the digests;
   - the schema versions;
   - the staging run, the staging approvers and the browser suite result;
   - the exact `git tag` command.
4. A **release manager** runs that command on their machine. The workflow never pushes it: a
   tag pushed with the workflow token would not start a workflow, and pushing is a human
   decision.

   ```bash
   git fetch origin main
   git tag -a release-<id> <main sha> -F - <<'TAG'
   …the lines from the summary…
   TAG
   git push origin release-<id>
   ```

   The tag must be **annotated**, and it must sit on the commit the candidate ran on.

## 2. Production delivery (workflow **Production**)

| Job | Environment | Credentials | What it does |
|---|---|---|---|
| verify | none | `GITHUB_TOKEN`, read only | See the list below. |
| plan | `production-read` | the **read-only** reader (`rbac/production-reader.yaml`) | `deploy.sh --plan`, shown in the run summary before anyone approves. |
| deploy | `production` (**required reviewers**) | the production deployer, only after approval | `deploy.sh` with the run's approvals. See the stages below. |

**verify** refuses the run unless all of these hold:

- **Environment protection, read through the API.** `production` has required reviewers,
  "prevent self-review" is on, administrators cannot bypass, and deployment policies are exactly
  tag `release-*` plus branch `main`. `production-read` admits the same refs. A YAML
  `environment:` line alone is never taken as proof of protection.
- **The tag:**
  - It is annotated and on main.
  - It names a successful Release candidate run on main, and that run's commit.
  - Its manifest hash equals the candidate artifact's hash.
  - Its backend and frontend lines equal the manifest's commits.
  - The manifest is byte-identical to the one in the staging promotion record.
  - That promotion passed its browser suite.
- **Development provenance:** every digest exists in GHCR and was built from the commits the
  manifest names.

**plan** reads but changes nothing. It holds no lock, cannot read Secrets and applies nothing.
It shows:

- every image whose digest changes, and the commit it was built from;
- per service, the schema now and after, and which migrations will run (contract migrations
  flagged);
- the schema check (whether this release can run on what production has applied);
- **rollback compatibility:** whether the release now live can still run after this one's
  migrations. If not, rollback after this deploy is a forward fix.
- the sealed-secret preflight: the controller is available and every catalogued SealedSecret is
  synced;
- any pending or failed earlier deploy.

The plan fails, so there is nothing to approve, while an earlier deploy is pending or the schema
check fails.

**Approving.** The deploy job waits for a required reviewer. Before approving, read the plan in
the run summary:

- Do the release id and both commits match the candidate you expect?
- Which services change?
- Is there a contract migration? If so, is rollback blocked afterwards, and is that accepted?
- Did the preflight warn?

Approve with a comment saying why. Reject to stop the run: nothing has changed in production.

**deploy** fetches the run's approvals (`/actions/runs/{id}/approvals`) and passes them to
`deploy.sh`. `deploy.sh` refuses `ENVIRONMENT=production` without an approval for the
`production` environment: a rejection, or an approval of another environment, does not count.
Then the usual stages run:

1. Lock: one deploy at a time, both in the workflow and in the cluster.
2. Schema check.
3. Full preflight.
4. **One-shot migration Jobs.**
5. **Rolling update in three waves:**
   - wave 1: domain services;
   - wave 2: gateway;
   - wave 3: frontend.

   Every Deployment uses maxSurge 1 / maxUnavailable 0 and runs 2 replicas, and each wave must
   be Ready within `ROLLOUT_TIMEOUT` (600 s).
6. **Bounded smoke and operational checks** (`SMOKE_TIMEOUT` 300 s):
   - running digests equal the manifest;
   - login sets Secure HttpOnly SameSite=Lax cookies;
   - refresh rotates the refresh cookie;
   - logout clears both cookies;
   - signed-in navigation works, and anonymous users are redirected to sign-in;
   - every static asset the pages reference is served, and cached as immutable;
   - health, readiness and Gateway routes.
7. **Record:** current, previous, history, schema, and the production record (tag, approvers,
   run).

The record and the logs are kept as the run artifact `production-record-<run>`.

## 3. When a deploy fails

A deploy that fails never reports success, and it never writes `current.json`. It writes
`last-failure.json`, and the run fails with the stage and the pod diagnostics (status, events,
logs). What happens to the workload depends on the stage:

| Failed at | Production afterwards | Recorded outcome |
|---|---|---|
| verify, plan, approval, lock, schema, preflight | unchanged (nothing applied) | `stopped before any Deployment changed` (from the lock on) |
| migrations | unchanged workloads; the migrations that succeeded stay applied, and `schema.json` records them | `stopped before any Deployment changed` |
| rollout or smoke, and the live release is **compatible** with the schema left behind | **automatic restore**: every Deployment this run changed goes back to its previous Kubernetes revision. That is the exact pod template from before (image, probes, resources, env), not the old digests rendered with the new configuration. Then it waits for Ready. | `restored <live release>` (only once Ready; otherwise `halted: restoring … did not become Ready`) |
| rollout or smoke, after a **contract** migration the live release cannot run on | **halted**: nothing is restored automatically | `halted: <live> is incompatible with the migrated schema` |

**Partial rollouts.** A halt can leave a mixed state. Waves already finished run the new release;
the wave that failed has its new pods not Ready, while its old pods keep serving
(maxUnavailable 0); later waves still run the old release. Look at it with:

```bash
kubectl -n ems-production get deploy -o custom-columns=NAME:.metadata.name,IMAGE:.spec.template.spec.containers[0].image,READY:.status.readyReplicas,UPDATED:.status.updatedReplicas
kubectl -n ems-production get configmap ems-release -o jsonpath='{.data.last-failure\.json}'
```

`current.json` still names the last release that passed. Resolve the halt by **fixing forward**:
a corrected release goes through development and staging, then a new tag. Or, if the plan shows
the target compatible, run the rollback below. Do not hand-edit Deployments: the next deploy
re-applies the recorded state.

**A stuck lock.** If a run died (a cancelled runner, for example), `ems-deploy-lock` stays and
every later deploy is refused, naming the holder. Check that the run is really gone, then:

```bash
kubectl -n ems-production delete configmap ems-deploy-lock
```

## 4. Schema compatibility

Migrations are expand/contract ([cd.md](cd.md#contract-migrations-the-emscontract-marker)):

- An **expand** migration (new tables, nullable columns, new indexes) leaves the previous
  release able to run. Rollback stays automatic.
- A migration marked `-- ems:contract` (drops, renames, tightened constraints) breaks the
  previous release.

`schema.json` keeps the highest version and the highest contract ever applied per service. A
release can run only if its own schema reaches every applied contract. So after a contract
migration:

- The **plan** says, before approval, that rolling back past this release is blocked.
- A failed rollout **halts** without restoring.
- `deploy.sh --rollback` refuses, and prints the forward-fix path.

The forward fix is a new release built on the contracted schema, through the normal flow. Never
"repair" production by deleting rows from `flyway_schema_history` or restoring a database to
make an old release fit: restoring data is a separate, deliberate recovery decision, outside
this runbook.

Rollback never runs migrations; the database stays at the newer schema. A data migration whose
effect the old release would misread is, for this purpose, a contract: mark it.

## 5. Rollback

**Workflow (normal path).** Actions → **Production** → *Run workflow* on `main`:

- `release` empty: roll back to `previous.json`, the healthy release before the current one.
- `release` = a release id from `history.json`: roll back to that release.

It runs the same plan as the reader, which shows whether the target is compatible with the
schema. Then it waits for the same approval, and runs `deploy.sh --rollback [RELEASE]`. That
command:

- locks;
- runs no migrations;
- rolls the target's exact digests in waves;
- runs the same smoke and operational checks;
- records the target as `current`. `previous` is cleared, because the release rolled back from
  is not a healthy fallback; the history keeps it.

**Operator command (break-glass).** Use this when GitHub is unavailable. It needs the production
deployer's credentials and an approval file, so the approval stays explicit and recorded:

```bash
cat > approval.json <<'EOF'
[{"user": {"login": "<approver>"}, "state": "approved", "comment": "<incident / reason>",
  "environments": [{"name": "production"}]}]
EOF
ENVIRONMENT=production APPROVAL_FILE=approval.json SMOKE_OPS=true \
  EMS_SMOKE_EMAIL=… EMS_SMOKE_PASSWORD=… deploy/release/deploy.sh --rollback [RELEASE]
```

Run it from a checkout of `main`. A rollback renders the target's digests with the checkout's
overlay, so a failure caused by **configuration** (a probe, a limit, an env value) is fixed by
reverting that configuration on main, not by rolling back images. The automatic restore after a
failed rollout already uses the previous pod templates exactly.

Previous digests stay pullable: production references GHCR digests, never tags. Do not delete
GHCR package versions that are named in `history.json`.

## 6. Frontend during deploy and rollback

The frontend image is bound to the same manifest as the backend; ems-frontend has no
production deploy of its own. Across a deploy or a rollback:

- **Cookies.** `access_token` and `refresh_token` are Secure, HttpOnly, SameSite=Lax, and set
  by the BFF. Both releases read them the same way. The smoke test checks login, refresh
  rotation and logout on every production deploy and rollback.
- **Refresh across releases.** Refresh tokens are signed with the identity key. Releases do not
  rotate it (key rotation is a separate, staged procedure: identity accepts the previous key).
  So a session started on one release refreshes on the other.
- **Navigation.** The protected pages render signed-in. Anonymous requests to them redirect to
  `/auth`.
- **Static assets.** Each Next.js build has its own content-hashed chunk names, and a frontend
  pod has only its own build's files. The Gateway therefore sends `/_next/static/` not to the
  frontend pods but to the **asset service** (`ems-frontend-assets`,
  `deploy/k8s/base/ems-frontend-assets`). Its pods hold two builds' static files: the release
  being deployed and the release live before it. Init containers copy them out of the two
  frontend images, pinned by the manifests' digests (`release.py render --previous`). It rolls
  in wave 1, so it is Ready with both builds before the frontend rolls in wave 3. A page from
  either build then finds its scripts throughout the rollout. On a restore after a failed
  deploy it keeps the failed release's files too, and on a rollback it holds the target and the
  release rolled back from.

  The server is the frontend image's own Node.js, running a short static server from a
  ConfigMap (`serve.js`): GET and HEAD under `/_next/static/` only, immutable caching, gzip for
  text. Same origin, so CORS and the content security policy are unchanged. Like the frontend,
  it accepts traffic only from the ingress controller.

  Each image also carries its commit as the Next.js `deploymentId`. A tab opened on the old
  build does a full reload on its next navigation instead of mixing builds. The smoke test
  checks that every referenced asset is served and cached as immutable.

## 7. One-time settings (an administrator)

The workflow verifies these on every run and refuses to deploy until they are in place. The
names below are the ones the workflow checks.

### GitHub environments (ems-backend)

| Environment | Protection | Variables / secrets |
|---|---|---|
| `production` | required reviewers (the release approvers); **prevent self-review** on; **allow administrators to bypass** off; deployment branches and tags: custom, tag `release-*` and branch `main` only | variables `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_DEPLOYER_SERVICE_ACCOUNT`, `GCP_PROJECT`, `GKE_CLUSTER`, `GKE_LOCATION`; secrets `EMS_SMOKE_EMAIL`, `EMS_SMOKE_PASSWORD`; variable `EMS_SMOKE_BOOTSTRAP=true` only for the first deploy |
| `production-read` | no reviewers; deployment branches and tags: tag `release-*` and branch `main` only | variables `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_READER_SERVICE_ACCOUNT`, `GCP_PROJECT`, `GKE_CLUSTER`, `GKE_LOCATION` |

In the UI: Settings → Environments → New environment. With the API, using a token that has
administration rights on the repository (reviewer ids from `GET /users/<login>` or
`GET /orgs/<org>/teams/<team>`):

```bash
H=(-H "Authorization: Bearer $ADMIN_TOKEN" -H "Accept: application/vnd.github+json")
R=https://api.github.com/repos/Nipun-Bandara/ems-backend
curl -fsS -X PUT "${H[@]}" "$R/environments/production" -d '{
  "prevent_self_review": true, "can_admins_bypass": false,
  "reviewers": [{"type": "User", "id": <approver id>}],
  "deployment_branch_policy": {"protected_branches": false, "custom_branch_policies": true}}'
curl -fsS -X PUT "${H[@]}" "$R/environments/production-read" -d '{
  "deployment_branch_policy": {"protected_branches": false, "custom_branch_policies": true}}'
for env in production production-read; do
  curl -fsS -X POST "${H[@]}" "$R/environments/$env/deployment-branch-policies" -d '{"name": "release-*", "type": "tag"}'
  curl -fsS -X POST "${H[@]}" "$R/environments/$env/deployment-branch-policies" -d '{"name": "main", "type": "branch"}'
done
```

Check it as the workflow will (any read token works on a public repository):

```bash
GITHUB_TOKEN=<read token> deploy/release/release.py protection production
GITHUB_TOKEN=<read token> deploy/release/release.py protection production-read --no-reviewers
```

Prevent self-review means the person who pushed the tag cannot approve its deploy. Configure at
least two approvers, so one person alone can never ship.

### Release tags and main

- A **tag ruleset** on `release-*` (Settings → Rules → Rulesets → New tag ruleset): restrict
  creations, updates and deletions, and add the release managers to the bypass list. Then only
  they can push a release tag, and a tag cannot be moved after its run. The workflow does not
  read rulesets. The gates it does check (the tag's content, the candidate, the approval) hold
  even without the ruleset: a tag pushed by anyone else still needs a required reviewer and must
  match a staging-verified candidate.
- **Branch protection on `main`** in both repositories: changes only by reviewed PR from
  `staging`.
- The candidate run must stay available: Actions artifacts are kept for 90 days. A candidate
  older than that cannot be tagged; merge again or re-run the workflow with `staging_run`.

### Cluster access (GKE, Workload Identity Federation)

There are two Google service accounts and no stored keys:

- `ems-production-deployer`: provider condition
  `assertion.repository == 'Nipun-Bandara/ems-backend' && assertion.environment == 'production'`.
  It gets credentials only inside the approved deploy job.
- `ems-release-reader`: provider condition `... && assertion.environment == 'production-read'`.

Both get `roles/container.clusterViewer` only. Inside the cluster:

```bash
kubectl kustomize deploy/k8s/overlays/production | deploy/release/release.py objects --admin - | kubectl apply -f -
sed 's/ems-development/ems-production/g; s/ems-deployer-development-/ems-deployer-production-/g;
     s/ems-deployer-preflight/ems-production-deployer-preflight/g; s/ems-deployer@/ems-production-deployer@/g;
     s/GCP_PROJECT/<project>/g' deploy/release/rbac/deployer.yaml | kubectl apply -f -
sed 's/GCP_PROJECT/<project>/' deploy/release/rbac/production-reader.yaml | kubectl apply -f -
```

The reader can read ConfigMaps, Deployments, pods and SealedSecret status in the production
namespaces, and the sealed-secrets controller's Deployment. It cannot read Secrets or change
anything.

### Still placeholders (item 53)

The production overlay maps every image to `ghcr.io/nipun-bandara/ems/*`. Its hosts, endpoints
and sealed secrets (`deploy/secrets/production`) are still `*.invalid` placeholders. Until an
administrator fills them, `validate.py --deployable` and the preflight refuse the render: the
workflow can verify and plan, and no deploy can succeed.

## 8. Rehearsal

`deploy/release/verify/production.sh` rehearses all of the above on a disposable kind cluster.
It uses:

- the production overlay through a laptop-sized test layer (`verify/app-production`);
- the real images of two releases;
- the production deployer and the release reader, as ServiceAccounts bound by the same RBAC
  files;
- `deploy.sh` exactly as the deploy job runs it.

The steps:

1. **Reader plan.** The reader plans and cannot change anything.
2. **Approval gate.** Without an approval nothing deploys; an approved release 1 runs its exact
   digests.
3. **Bad readiness probe.** Release 2 with a bad readiness probe halts. Release 1's previous
   pod templates are restored, and the failure is recorded rather than a release.
4. **Release 2.** Release 2 rolls out while users' requests and static assets are probed.
5. **Rollback.** An operator rollback to release 1 passes the smoke test and a Chromium sign-in.
   Then release 2 is deployed again.

It runs locally only and never contacts GitHub or a real cluster. The GitHub side (tag
verification, environment protection checks, the candidate selection, the approval record) is
covered by offline tests that run the workflows' own step scripts against a GitHub API stub.

### Results of the last run (2026-12-31)

All 43 checks passed, in 13 minutes on a laptop.

Release 1 was `70ccef9d8366-ffc3c70865ba`: backend 70ccef9, frontend ffc3c70 (Next 16.2.4).
Release 2 was `5b5048be8a52-917982c75d06`: identity-service rebuilt with Flyway V9 (expand
only), the other services carried over, frontend 917982c (Next 16.4.6).

| Step | Result |
|---|---|
| Reader | It reads the record and Deployments, and nothing else: no Secret, no change, no Job, no lock. Its plan lists digests and migrations V1..V8 per service, and shows the sealed-secret preflight failure (no controller here) as a warning. |
| Approval gate | No approval, or an approval of another environment: refused before the lock; no Deployment, no record. |
| Approved release 1 | 10 migration Jobs, three waves Ready, all 12 Deployments on exactly the manifest's digests, 2 Ready replicas of identity-service and ems-frontend. The full operational smoke passed (65 checks): Secure HttpOnly SameSite=Lax cookies, refresh rotation, signed-in `/dashboard` and `/profile`, the anonymous redirect, every static asset served and immutable. The record names the approver and the tag. |
| Bad readiness probe (release 2) | Wave 1 was never Ready, and the deploy failed at `rollout` within the 120 s bound. No success was reported or recorded: `current` stayed release 1, and `last-failure` reads `rollout, restored <release 1>`. identity-service went back to its previous revision: release 1's digest **and its own readiness probe**, not release 2's broken configuration. The frontend (wave 3) was never touched. `schema.json` records V9 (the migration had run; release 1 is compatible with it). The lock was released, and release 1 passed the full smoke afterwards. Throughout, every signed-in request was served (151, all 200). |
| Release 2 | Deployed with no Job (V9 already applied); all 12 digests exactly the manifest's; `current` release 2, `previous` release 1. |
| Rollback plan (reader) | Release 1 compatible with the V9 schema. |
| Operator rollback | `deploy.sh --rollback` returned to release 1 with no migrations and passed the full smoke. `current` is release 1; the history keeps both manifests for later rollbacks. |
| Browser (Chromium) on the rolled-back release | Sign-in, `/dashboard` and `/profile`, a reload with only the refresh cookie, every script 200, Secure HttpOnly cookies. |
| Roll forward | Release 2 deployed again after the rollback. |
| Leak check | The smoke account's password appears in no deploy output, plan or log. |

**Static assets and availability while the frontend rolled.** Two probes ran during each
rollout. One fetched a fresh `/auth` page and every script it references, as fast as it could.
The other made a signed-in request every second.

| Rollout | Page rounds | Rounds with a failed script | Signed-in requests not 200 |
|---|---|---|---|
| Release 1 → 2 | 245 | **0** | 0 of 67 |
| Rollback 2 → 1 | 278 | **0** | 0 of 65 |

The run before the asset service measured **14 of 284 rounds (about 5 %)** with scripts that
answered 404 during the same rollout: 82 scripts in all. The HTML came from a pod of one build,
and a script request went to a pod of the other. The asset service (section 6) removed that.
During the rollout it held the static files of both builds.

**Found and fixed by the rehearsal:**
- The deployer's Role could not manage PodDisruptionBudgets, so the first staging or production
  deploy would have failed at wave 1. Development has no PDBs, so its rehearsal never hit this.
- The smoke test's asset check could not read binary assets.

**Not exercised:** real GKE, Workload Identity, the GitHub environments and their approval UI,
GHCR, and a real sealed-secrets controller. The offline tests cover the workflow logic against a
GitHub API stub.
