# Secrets, signing keys and private dependencies

How EMS gets credentials into a cluster without ever committing one. It covers the Sealed
Secrets controller, the catalogue of every Secret an environment needs, sealing values, the
identity signing keys and their rotation, backup of the sealing keys, rotating credentials,
the release preflight and secret scanning in CI. PostgreSQL and RabbitMQ logins are described in
[postgres.md](postgres.md) and [rabbitmq.md](rabbitmq.md); the application overlays in
[deployment.md](deployment.md).

| Path | What it holds |
| --- | --- |
| `deploy/platform/sealed-secrets/controller/` | Pinned controller and kubeseal (`versions.env`), `install.sh`, the controller patch, `keys.sh` (sealing-key backup and restore) |
| `deploy/secrets/catalogue.yaml` | Every Secret: name, namespace, keys, who creates the value, where it is required. Names only |
| `deploy/secrets/seal.py` | Seals values for an environment; generates signing keys; maintains the published key set |
| `deploy/secrets/preflight.py` | Reports every missing Secret, certificate, key and endpoint before a release; the CI catalogue check |
| `deploy/secrets/<env>/` | What is committed for an environment: `sealing-cert.pem` (public), `sealed/*.yaml` (SealedSecrets), `jwks.json` (public keys), `kustomization.yaml` (maintained by `seal.py`) |
| `deploy/k8s/overlays/components/secrets/` | Application side: the Redis login, and the gateway verifying tokens against the published key set |
| `.gitleaks.toml`, `.gitleaksignore` | Secret-scanning configuration and the reviewed historical findings |
| `deploy/platform/sealed-secrets/verify/` | Disposable kind run of everything on this page (`verify.sh`) |

Nothing in the repository decrypts anything. A SealedSecret can be decrypted only by the
controller of the cluster it was sealed for, and only into the namespace and name it was sealed
for.

## Controller

Sealed Secrets **v0.41.2**: the controller (`docker.io/bitnami/sealed-secrets-controller:0.41.2`)
and the `kubeseal` CLI of the same release. Run on Kubernetes 1.35 in verification.

```bash
deploy/platform/sealed-secrets/controller/install.sh      # once per Kubernetes cluster
```

- **Pinning.** The release publishes a checksum for `kubeseal` only. `versions.env` records that
  one, plus the sha256 of the `controller.yaml` that was reviewed for this pin (one Deployment in
  `kube-system`, its RBAC and the `SealedSecret` CRD). `install.sh` refuses a manifest that does
  not match, and `seal.py` refuses a `kubeseal` that does not match. Upgrade controller and
  `kubeseal` together, after a key backup.
- **One controller per cluster**, in `kube-system` under its default name, where `kubeseal` looks
  for it. It serves every environment namespace on that cluster.
- **No automatic key renewal** (`--key-renew-period=0`). The release default creates a new
  sealing key every 30 days, which would make every backup incomplete within a month. Here a new
  key appears only through the [sealing-key rotation](#rotating-the-sealing-key) below. Either way,
  the controller keeps every key it has had, so older SealedSecrets keep decrypting.
- **Re-runnable.** `install.sh` uses server-side apply and never touches the sealing keys.

## Catalogue

`deploy/secrets/catalogue.yaml` is the single list. `preflight.py repo` (run in CI) fails if an
application overlay references a Secret that is not in it.

| Secret | Namespace | Keys | Source | Required in |
| --- | --- | --- | --- | --- |
| `<svc>-service-db`, `<svc>-service-db-migrator` | app | `username`, `password` | provisioned: `deploy/database/provision.sh credentials` | all |
| `ems-<svc>-app`, `ems-<svc>-migrator` | postgres | `username`, `password` | provisioned (same values, database side) | all |
| `ems-postgres-backup-s3` | postgres | `ACCESS_KEY_ID`, `ACCESS_SECRET_KEY` | supplied by the object-storage owner | all |
| `<svc>-rabbitmq` | app | `username`, `password` | provisioned: `deploy/platform/rabbitmq/tools/provision.sh credentials` | all |
| `ems-rabbitmq-user-<svc>`, `ems-rabbitmq-user-replay` | rabbitmq | `username`, `password` | provisioned (same values, broker side) | all |
| `ems-redis` | app | `password` (`username` optional) | supplied by the Redis owner | staging, production |
| `ems-storage` | app | `access-key`, `secret-key` | supplied by the object-storage owner | all |
| `notification-smtp` | app | `username`, `password` | supplied by the mail relay owner | staging, production |
| `identity-jwt` | app | `jwt-private.pem`, `jwt-public.pem` | generated: `seal.py jwt-keygen` | all |
| `ems-tls` | app | `tls.crt`, `tls.key` | supplied by the CA for `PUBLIC_HOST` (or a cert-manager Certificate of that name) | all |
| `document-letter-ai` | app | `api-key` | supplied by the AI provider account owner | optional everywhere |
| ConfigMap `identity-jwks` (public) | app | `jwks.json` | `seal.py jwt-keygen` / `jwks` | all |

Namespaces: app is `ems-<env>`, postgres is `ems-<env>-postgres`, rabbitmq is `ems-<env>-rabbitmq`.
`<svc>` is each of the ten services. Not in the catalogue, because cert-manager or the operators
create and rotate them themselves: the PostgreSQL and RabbitMQ CA and server certificates.

**Provisioned** values are generated inside the cluster by the platform scripts and never seen
by a person. That remains the primary path for database and broker logins. `seal.py capture`
can seal a copy into the repository, so that a rebuilt cluster gets the same passwords back
instead of new ones; see [Recovery copies](#recovery-copies-of-provisioned-secrets).

## Sealing values

The coding agent and CI never create real credentials. An operator with access to the
environment's cluster does, on their own machine:

```bash
deploy/secrets/seal.py template staging                     # which value files are expected
deploy/secrets/seal.py fetch-cert staging --context <ctx>   # once per cluster, and after a key rotation
# Put each value in DIR/<secret>/<key>, one file per key, DIR outside the repository.
deploy/secrets/seal.py seal staging ems-redis ems-storage notification-smtp --from DIR
git add deploy/secrets/staging && git commit                # SealedSecrets and public files only
kubectl --context <ctx> apply -k deploy/secrets/staging
```

- **Values stay out of view.** `seal.py` reads each value from a file and hands it to `kubeseal`
  on stdin. Values never appear in its arguments, its output, a log or a file in the
  repository. It refuses a values directory inside the repository, and refuses files that do not
  match the catalogue's keys. Delete `DIR` (or keep it only in the team's secret store) afterwards.
- **The cluster's actual certificate.** `fetch-cert` takes it from the named context's
  controller and stores it as `deploy/secrets/<env>/sealing-cert.pem`, so sealing itself needs no
  cluster access. Naming the context explicitly is deliberate: sealing for the wrong cluster is
  the one mistake nothing catches later. `preflight.py --context` compares the stored certificate
  with the cluster's.
- **Strict scope.** Every SealedSecret is sealed with `--scope strict`: the name and namespace
  are part of the encryption. Copied to another namespace, or renamed, it does not decrypt and no
  Secret appears (the SealedSecret reports `Synced=False`). `preflight.py` rejects a committed
  SealedSecret with namespace-wide or cluster-wide scope.
- **Labels the operators need** are added automatically: `cnpg.io/reload=true` on the database
  side, `rabbitmq.com/topology-operator=true` on the broker side.

### Recovery copies of provisioned Secrets

```bash
deploy/secrets/seal.py capture staging identity-service-db ems-identity-app --context <ctx>
```

reads the live Secret and seals it with its labels and type. Values pass from `kubectl` to
`kubeseal` in memory only. Capture both copies of a login (application side and database or
broker side) in the same change, as for rotation. `capture` refuses to run if the cluster's
sealing certificate differs from the committed one.

## Signing keys

identity-service signs access and refresh tokens with an RSA key read from Secret
`identity-jwt` (PKCS#8 private key, X.509 public key). Outside the development profile it
refuses to start without one. Because the key comes from a Secret and not from the pod, **a
restart, a rollout or a reschedule keeps the signing identity**: the same `kid` (the RFC 7638
thumbprint), and every token issued before stays valid.

The gateway does not ask identity for its key. With `components/secrets` it verifies access
tokens against ConfigMap `identity-jwks`, mounted at `/etc/ems/jwks/jwks.json`
(`JWKS_URI=file:...`). That set lists every key whose tokens may still be in use, which is what
lets a rotation overlap: identity signs with one key while the previous one is still accepted.
identity-service reads the same set (`JWT_VERIFICATION_KEYS_PATH`): it verifies a refresh token
with its current key, or with the published key its `kid` names, so a refresh token signed with
the previous key keeps working too. A `kid` that is not published is refused, and so is a token
that names a published `kid` but was signed with another key. `deploy/secrets/<env>/jwks.json` is
public and committed. `preflight.py --context`
fails if identity's current key is not in the published set, since the gateway would then reject
every new token.

```bash
deploy/secrets/seal.py jwt-keygen staging --out DIR     # 3072-bit RSA in DIR/identity-jwt, public key added to jwks.json
deploy/secrets/seal.py jwks staging list
deploy/secrets/seal.py jwks staging retire <kid>        # refuses to remove the last key
```

### Rotating the signing key

Timings: access tokens live 15 minutes (`JWT_EXPIRATION`) and refresh tokens 7 days
(`JWT_REFRESH_EXPIRATION`). The gateway caches the key set for 5 minutes and re-reads it at once
for an unknown `kid` (at most every 30 seconds). identity re-reads it at most every 30 seconds.
The kubelet updates a mounted ConfigMap within about a minute.

1. **Generate** key B: `seal.py jwt-keygen <env> --out DIR`. The key set is now {A, B}.
2. **Publish** the set first: commit and `kubectl apply -k deploy/secrets/<env>`. Wait until the
   gateway sees it: `kubectl exec deploy/api-gateway -- cat /etc/ems/jwks/jwks.json` lists both.
3. **Switch identity**: `seal.py seal <env> identity-jwt --from DIR`, apply, then
   `kubectl rollout restart deploy/identity-service`. New tokens carry `kid` B. Access and refresh
   tokens signed with A are still accepted, because A is still published. Each refresh issues a
   new refresh token, signed with B.
4. **Wait** before retiring A. After 25 minutes (15-minute access tokens, 5-minute cache,
   propagation and clock skew) no access token signed with A is left. Refresh tokens signed with
   A can last 7 days: keeping A published that long means nobody has to sign in again; retiring
   it earlier ends the sessions that have not refreshed since the switch. For a routine rotation,
   wait the 7 days.
5. **Retire** A: `seal.py jwks <env> retire <kid A>`, commit, apply. Within about 6 minutes the
   gateway and identity refuse tokens signed with A. Delete key A's private file.

**Compromised key.** Skip the overlap: generate B, publish {B} only, switch identity. Every
existing token stops working within about 6 minutes, and everyone signs in again. Also revoke
refresh-token rows in Redis if the attacker could have minted refresh tokens.

## Sealing keys

The controller's private key can decrypt every SealedSecret committed for its cluster. Losing it
means re-sealing every value; leaking it means rotating every credential.

```bash
deploy/platform/sealed-secrets/controller/keys.sh backup FILE    # mode 600; never committed
deploy/platform/sealed-secrets/controller/keys.sh restore FILE
```

- **Backup** right after installing the controller and after every sealing-key rotation. Store
  `FILE` offline in the team's secret store, never in the repository or CI. It is complete until
  the next rotation, because automatic renewal is off.
- **Restore** a rebuilt cluster in this order: `keys.sh restore FILE`, **then** `install.sh`, then
  `kubectl apply -k deploy/secrets/<env>`. Restoring first means the controller starts with the
  old key instead of generating a new one, so every committed SealedSecret decrypts and the
  committed `sealing-cert.pem` stays valid. If the controller is already running, `restore`
  restarts it so it loads the key.

### Rotating the sealing key

Do it after a suspected leak of a key backup, or on a schedule (for example yearly).

1. Create a new key: `kubectl -n kube-system set env deploy/sealed-secrets-controller
   SEALED_SECRETS_KEY_CUTOFF_TIME="$(date -R)"` restarts the controller, which then generates one
   new active key because the latest is older than the cutoff. Old keys stay and keep
   decrypting. The variable can stay: later restarts find a key newer than the cutoff.
   `preflight.py --context` now reports the committed certificate as outdated.
2. `seal.py fetch-cert <env> --context <ctx>` for every environment on that cluster, and re-seal
   every value (`seal` from the value store, `capture` for provisioned ones), then commit.
3. `keys.sh backup` again.
4. **After a leak** this is not enough: anyone with the old key can still read the old ciphertext
   in git history. Rotate every credential sealed with it (next section), then delete the old key
   Secret from `kube-system` and restart the controller.

## Rotating credentials

Change the value at its source first (or accept both old and new values), then the Secret, then
restart what reads it. Pods read Secrets as environment variables at start, so a running pod
keeps the old value until restarted. The two exceptions read files: identity's signing key (read
at start as well) and the gateway's key set (picked up live).

| Credential | How | Restart |
| --- | --- | --- |
| Database login | Both copies in one change ([postgres.md](postgres.md#rotation)). CloudNativePG applies the new role password within seconds | `rollout restart` the service right after; its migration Job uses the migrator copy at its next run |
| RabbitMQ login | Both copies in one change ([rabbitmq.md](rabbitmq.md)); the topology operator updates the user | `rollout restart` the service |
| Redis | Add the new password to the Redis ACL user, re-seal `ems-redis`, apply, restart, then remove the old password | api-gateway, identity-service |
| Object storage | Create the new key at the provider, re-seal `ems-storage`, apply, restart, then revoke the old key | claim-, document-, employee-, recruitment-service |
| SMTP | As object storage, with `notification-smtp` | notification-service |
| AI provider | As object storage, with `document-letter-ai` | document-service |
| Backup store | Re-seal `ems-postgres-backup-s3`; the Barman Cloud plugin reads it per operation | none |
| Public TLS | Re-seal `ems-tls` (or let cert-manager renew it) | none: the Gateway controller reloads it |
| Signing key | [Rotating the signing key](#rotating-the-signing-key) | identity-service |

After any restart, check the service's readiness and its connection metrics before retiring the
old value. `kubectl rollout restart` keeps the service available, because the disruption budgets
and readiness probes hold back the next pod until the previous one is ready.

## Private dependencies

The Kubernetes overlays do not create Redis, object storage, SMTP or the public certificate.
Each must exist, provisioned or supplied by its owner, before the first release. Each overlay's
`environment.env` names its endpoint, and its egress NetworkPolicy names its address. Until then
they hold `.invalid` hosts and RFC 5737 addresses, which `preflight.py` reports.

| Dependency | Endpoint (environment.env) | Egress policy | Credentials |
| --- | --- | --- | --- |
| PostgreSQL | `POSTGRES_HOST` (the environment's CloudNativePG cluster) | `egress-postgres` | provisioned |
| RabbitMQ | `RABBITMQ_HOST` (the environment's operator-run broker) | `egress-rabbitmq` | provisioned |
| Redis | `REDIS_HOST`, `REDIS_PORT` | `egress-redis` | `ems-redis` |
| Object storage | `STORAGE_ENDPOINT`, `STORAGE_PUBLIC_ENDPOINT` | `egress-storage` | `ems-storage` |
| SMTP | `MAIL_HOST`, `MAIL_FROM` | `egress-smtp` | `notification-smtp` |
| Public host | `PUBLIC_HOST` | ingress | `ems-tls` |

Each environment gets its own Redis instance (or an ACL user restricted to its own key prefix),
its own bucket and its own key, as for databases. A managed Redis with TLS also needs
`SPRING_DATA_REDIS_SSL_ENABLED=true` in the overlay's `runtime.env`.

## Release preflight

```bash
deploy/secrets/preflight.py <env>                    # what the repository still lacks
deploy/secrets/preflight.py <env> --context <ctx>    # and what the cluster lacks
```

One line per check (`OK`, `MISSING`, `FAIL`, `INFO`), and exit status 1 if anything is missing.
A release to an environment requires both to pass, after `deploy/k8s/overlays/validate.py
--deployable`. It checks:

- every endpoint in the table above is real, and no egress policy points at a placeholder;
- the sealing certificate is present and valid for at least 30 days, and matches the cluster's;
- the key set is published and contains identity's current signing key;
- every required Secret is sealed in the repository or present in the cluster, with every key
  non-empty, and every SealedSecret decrypted (`Synced=True`);
- the controller is running.

In a cluster it reads key names and value lengths only, and the public half of `identity-jwt`.
It never prints a value.

Order of a first deployment, after the PostgreSQL and RabbitMQ steps of their own pages:

```bash
deploy/platform/sealed-secrets/controller/install.sh
deploy/platform/sealed-secrets/controller/keys.sh backup FILE            # store it offline
deploy/secrets/seal.py fetch-cert <env> --context <ctx>
deploy/secrets/seal.py jwt-keygen <env> --out DIR
deploy/secrets/seal.py seal <env> identity-jwt ems-redis ems-storage notification-smtp ems-tls --from DIR
kubectl apply -k deploy/secrets/<env>
deploy/secrets/preflight.py <env> --context <ctx>                        # must pass
kubectl apply -k deploy/k8s/overlays/<env>
```

## Secret scanning

CI job **Secret scan** runs on every pull request:

- **gitleaks 8.30.1** (container pinned by digest) over the **whole git history**, with
  `--redact`, so a finding names the file, line and rule but never the value. Its default rules,
  plus two narrow exceptions in `.gitleaks.toml`: pinned sha256 checksums, and SealedSecret
  ciphertext, which is allowed only inside `deploy/secrets/<env>/sealed/`.
- `preflight.py repo`: the catalogue matches the overlays, every committed SealedSecret is
  strict-scoped, and no plaintext `Secret` or `secretGenerator` literal is committed under
  `deploy/`.

gitleaks was chosen because it is widely supported, runs offline from one container without an
account, and scans history as well as the working tree.

**Reviewed findings.** `.gitleaksignore` lists the findings already in history, each reviewed:
five false positives (a checksum, a URL, fixed test UUIDs) and one real value. That is the
HS256 `JWT_SECRET` of the original Compose setup, committed in two `.env.example` files in
`44fc4cf` and removed by the RS256 migration in `e34c36a`. Nothing verifies HS256 tokens any more
(the gateway pins RS256), so it grants nothing. Treat it as burned and never reuse it. History
is not rewritten. Add a fingerprint to `.gitleaksignore` only after reviewing the finding in a
pull request. A real credential is rotated, never ignored.

Locally:

```bash
docker run --rm -v "$PWD:/repo:ro" zricethezav/gitleaks:v8.30.1 git /repo \
  --config /repo/.gitleaks.toml --gitleaks-ignore-path /repo/.gitleaksignore --redact
```

## Verification

```bash
deploy/platform/sealed-secrets/verify/verify.sh        # KEEP=1 leaves the cluster running
```

Last run: **49 passed, 0 failed** (kind v0.31.0, Kubernetes v1.35.0, one node). Every value was
generated per run in a temporary directory outside the repository and deleted at exit.

| Area | What was shown |
| --- | --- |
| Repository | `preflight.py repo` passes, and refuses a plaintext Secret placed in `deploy/secrets`. gitleaks over all 68 commits finds nothing beyond the reviewed list. `preflight.py production` lists 17 missing prerequisites: placeholder Redis, storage and SMTP endpoints and egress, the sealing certificate, the key set and the supplied Secrets. |
| Controller | Installed from the checksum-pinned manifest; a modified manifest is refused before anything is applied; re-runnable; automatic renewal off; one key. |
| Sealing | `fetch-cert` took the cluster's certificate and refused an unknown context. A harmless test Secret decrypted in `ems-staging` with the exact value. The same SealedSecret copied to `ems-development`, or renamed, reported "no key could decrypt secret" and created no Secret. |
| Preflight | Against the empty environment it reported all 67 required staging Secrets and the key set missing. With identity's key set published but lacking its current key, it reported FAIL. |
| Services | identity-service and api-gateway ran on four SealedSecrets (`identity-jwt`, `identity-service-db`, `identity-rabbitmq`, `ems-redis`), decrypted with the exact values sealed. `seal.py` refused a values directory inside the repository, and no value appeared in its output. gitleaks accepts the SealedSecrets at their committed path. Redis required a password: identity's refresh-token rows and the gateway's rate-limit counters were both written with the sealed login. |
| Restart | After a rolling restart identity signed with the same `kid`, a token issued before the restart was accepted, and a refresh token issued before it was honoured. `seal.py`'s RFC 7638 `kid` matched the one identity serves. |
| Rotation | The running gateway saw the key set {A, B} 55 s after it was applied, without a restart. After identity switched to B, an access token signed with A and one signed with B were both accepted, and a refresh token signed with A was honoured and replaced by one signed with B. After A was retired, access tokens signed with A were refused 272 s later (tokens signed with B stayed valid throughout), and identity refused a refresh token signed with A (401). `seal.py` refused to retire the last key. |
| Key backup | The controller, its key and two decrypted Secrets were deleted. Restoring the backup before reinstalling generated no new key, re-created both Secrets and kept the committed certificate valid. |
| Key rotation | A cutoff time added a second key and preflight flagged the committed certificate. Old SealedSecrets still decrypted. After `fetch-cert`, a re-sealed value decrypted and the certificate matched again. The next backup held both keys. |
| Leaks | No generated value or private-key line appeared in the run's output or in any committable file. |

### Not exercised

- A real staging or production cluster: nothing is sealed for them yet, because sealing needs
  each cluster's own certificate (`fetch-cert`) and values from their owners. Until then
  `deploy/secrets/<env>/` holds only an empty `kustomization.yaml`, and the preflight lists what
  is missing.
- Real Redis, object storage, SMTP and the public certificate: their endpoints are still
  placeholders. The test Redis was a local stand-in with a password.
- The CI job itself: its gitleaks command and `preflight.py repo` were run locally with the same
  image digest and arguments, not on GitHub Actions.
- An offline store for the sealing-key backup: which one the team uses is an organisational
  choice.
- Database and broker logins as SealedSecrets (`capture`): the code path is the same `kubeseal`
  call as `seal`, but it was not run against those platforms' Secrets here.
