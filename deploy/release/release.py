#!/usr/bin/env python3
"""Build-once release tooling for EMS (docs/cd.md).

    release.py plan [--head SHA] [--all] [--github-output FILE]
        Which backend images a development merge must rebuild. For each image it reads the
        source revision of the last image published from development (tag `development`) and
        rebuilds only if that image's inputs changed since: its module, every shared module it
        depends on (ems-common), or the reactor build files. Prints JSON.
    release.py resolve REF
        Digest and labels of an image in its registry, e.g. REGISTRY/api-gateway:sha-<sha>.
    release.py pair --trigger backend|frontend --sha SHA --candidate SHA
        Paired-change rule: when the merged PR's branch also exists as a PR in the other
        repository, the release waits until that PR is merged and its image is the candidate.
    release.py assemble --backend-sha SHA --frontend-ref REF [--built DIR] [--pairing FILE]
                        [--evidence NAME=FILE ...] --out FILE
        Writes the release manifest: both repository SHAs, every image by digest with its source
        SHA, Flyway schema versions and the evidence the release was built and tested with.
    release.py record IMAGE REF --sha SHA --out-dir DIR
        After a push: the image's digest, read back from the registry, as a build record.
    release.py baseline REPORT.json... --expires YYYY-MM-DD --out FILE
        A Trivy ignore file accepting exactly the findings in these reports until the date (the
        scan baseline, docs/cd.md): a new finding still fails, and so does every baselined one
        once it expires.
    release.py validate MANIFEST
    release.py render MANIFEST OUT_DIR [--overlay DIR]
        A kustomization over the development overlay with every image pinned to its digest.
    release.py hold RENDERED_YAML LIVE_DEPLOYMENTS_JSON --wave N
        The render with every Deployment of a later wave kept at its live image (ordered rollout).
    release.py objects --admin|--deploy FILE|-
        Split a render: the environment's guardrails an administrator applies (Namespace,
        ResourceQuota, LimitRange) from what the deployer applies (everything else).
    release.py wave MANIFEST N
        The Deployments of wave N, one per line.

Promotion (docs/cd.md, "Staging"):
    release.py select --frontend-branch staging [--head REF] [--run ID] --out-dir DIR
        The development release to promote: the newest successful run of the Release workflow
        on development whose manifest's backend SHA is in this branch's history and whose
        frontend SHA is in the frontend's branch, provided neither branch carries image changes
        newer than it. Downloads its manifest; prints status ready or hold with the reason.
    release.py provenance MANIFEST SOURCE_JSON
        Checks a selected manifest against the run that produced it (successful, development,
        this repository, same backend SHA and run), its contract evidence for exactly this pair,
        and every image in the registry carrying the source SHA the manifest names.
    release.py compat TARGET_MANIFEST --schema SCHEMA_JSON
        May TARGET run against the environment's schema (the high-water mark recorded with its
        releases)? Blocked when a contract migration newer than TARGET's own migrations has been
        applied (`-- ems:contract`, docs/postgres.md); prints the forward-fix path.
    release.py highwater [SCHEMA_JSON] MANIFEST
        The schema high-water mark after deploying MANIFEST: per service the highest migration
        and the highest contract migration ever applied.

Registry access: anonymous, or REGISTRY_USERNAME / REGISTRY_PASSWORD. Hosts listed in
REGISTRY_INSECURE (comma-separated, e.g. localhost:5001) are reached over plain HTTP.
GitHub API (pair, select, provenance): GITHUB_TOKEN, GITHUB_API_URL.
"""
import argparse
import base64
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import zipfile
import io
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
CONFIG = yaml.safe_load((HERE / "images.yaml").read_text())
SCHEMA = "ems.release/v1"
DIGEST = re.compile(r"^(?P<repo>[^@\s]+)@(?P<digest>sha256:[0-9a-f]{64})$")
SHA = re.compile(r"^[0-9a-f]{40}$")
REVISION = "org.opencontainers.image.revision"
SOURCE = "org.opencontainers.image.source"
MANIFEST_TYPES = ", ".join([
    "application/vnd.oci.image.index.v1+json",
    "application/vnd.docker.distribution.manifest.list.v2+json",
    "application/vnd.oci.image.manifest.v1+json",
    "application/vnd.docker.distribution.manifest.v2+json",
])


def die(msg, code=1):
    print(f"release: {msg}", file=sys.stderr)
    sys.exit(code)


def registry():
    return os.environ.get("EMS_REGISTRY", CONFIG["registry"]).rstrip("/")


def git(*args, cwd=REPO):
    return subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, check=True).stdout


# --- registry ---------------------------------------------------------------------------------
def _split(ref):
    host, _, rest = ref.partition("/")
    if "@" in rest:
        name, _, reference = rest.partition("@")
    else:
        name, _, reference = rest.rpartition(":") if ":" in rest else (rest, "", "latest")
    return host, name, reference


def _get(url, accept, token=None, basic=None):
    req = urllib.request.Request(url, headers={"Accept": accept})
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    elif basic:
        req.add_header("Authorization", "Basic " + base64.b64encode(basic.encode()).decode())
    return urllib.request.urlopen(req, timeout=30)


def _token(challenge):
    params = dict(re.findall(r'(\w+)="([^"]*)"', challenge))
    query = urllib.parse.urlencode({k: v for k, v in params.items() if k in ("service", "scope")})
    user, password = os.environ.get("REGISTRY_USERNAME"), os.environ.get("REGISTRY_PASSWORD")
    resp = _get(f"{params['realm']}?{query}", "application/json", basic=f"{user}:{password}" if user and password else None)
    body = json.load(resp)
    return body.get("token") or body.get("access_token")


def _fetch(host, path, accept, auth):
    insecure = {h.strip() for h in os.environ.get("REGISTRY_INSECURE", "").split(",") if h.strip()}
    url = f"{'http' if host in insecure else 'https'}://{host}/v2/{path}"
    try:
        return _get(url, accept, token=auth.get("token"))
    except urllib.error.HTTPError as e:
        if e.code != 401 or "token" in auth:
            raise
        auth["token"] = _token(e.headers.get("WWW-Authenticate", ""))
        return _get(url, accept, token=auth["token"])


def resolve(ref):
    """(repository, digest, labels) of REF as its registry serves it; labels from linux/amd64."""
    host, name, reference = _split(ref)
    auth = {}
    try:
        resp = _fetch(host, f"{name}/manifests/{reference}", MANIFEST_TYPES, auth)
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise
    body = resp.read()
    digest = resp.headers.get("Docker-Content-Digest") or "sha256:" + hashlib.sha256(body).hexdigest()
    manifest = json.loads(body)
    if "manifests" in manifest:  # index: labels of the linux/amd64 image
        entries = [m for m in manifest["manifests"]
                   if m.get("platform", {}).get("os") == "linux" and m.get("platform", {}).get("architecture") == "amd64"]
        if not entries:
            return f"{host}/{name}", digest, {}
        manifest = json.loads(_fetch(host, f"{name}/manifests/{entries[0]['digest']}", MANIFEST_TYPES, auth).read())
    config = json.loads(_fetch(host, f"{name}/blobs/{manifest['config']['digest']}", "*/*", auth).read())
    return f"{host}/{name}", digest, (config.get("config") or {}).get("Labels") or {}


# --- plan ------------------------------------------------------------------------------------
def backend_images():
    return {n: i for n, i in CONFIG["images"].items() if i["repository"] == "backend"}


def inputs(image):
    """The paths whose content goes into a backend image."""
    module = CONFIG["images"][image]["module"]
    pom = (REPO / module / "pom.xml").read_text()
    shared = [m for m in CONFIG["shared_modules"] if f"<artifactId>{m}</artifactId>" in pom]
    return [f"{module}/", *[f"{m}/" for m in shared], *CONFIG["build_inputs"]]


def changed_since(base, head, paths):
    out = git("diff", "--name-only", f"{base}..{head}", "--", *paths)
    return [line for line in out.splitlines() if line]


def is_ancestor(base, head):
    return subprocess.run(["git", "merge-base", "--is-ancestor", base, head], cwd=REPO,
                          capture_output=True).returncode == 0


def plan(args):
    head = git("rev-parse", args.head).strip()
    result = {}
    for image in backend_images():
        entry = {"inputs": inputs(image)}
        if args.all:
            entry.update(rebuild=True, reason="--all")
        else:
            found = resolve(f"{registry()}/{image}:development")
            last = found[2].get(REVISION) if found else None
            if not found:
                entry.update(rebuild=True, reason="no image published from development yet")
            elif not last or not SHA.match(last):
                entry.update(rebuild=True, reason="published image has no source revision label")
            elif not is_ancestor(last, head):
                entry.update(rebuild=True, reason=f"published image's source {last[:12]} is not in this history")
            else:
                changed = changed_since(last, head, entry["inputs"])
                entry.update(last_source=last, rebuild=bool(changed),
                             reason=(f"{len(changed)} input file(s) changed since {last[:12]}, e.g. {changed[0]}"
                                     if changed else f"inputs unchanged since {last[:12]}"))
        result[image] = entry
    rebuild = [i for i, e in result.items() if e["rebuild"]]
    modules = [CONFIG["images"][i]["module"] for i in rebuild]
    out = {"head": head, "rebuild": rebuild, "modules": modules, "images": result}
    print(json.dumps(out, indent=2))
    if args.github_output:
        with open(args.github_output, "a") as f:
            f.write(f"rebuild={json.dumps(rebuild)}\nmodules={','.join(modules)}\nany={'true' if rebuild else 'false'}\n")


# --- pairing ---------------------------------------------------------------------------------
def github(path):
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com").rstrip("/")
    req = urllib.request.Request(f"{api}{path}", headers={"Accept": "application/vnd.github+json"})
    if os.environ.get("GITHUB_TOKEN"):
        req.add_header("Authorization", f"Bearer {os.environ['GITHUB_TOKEN']}")
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.load(resp)


def pair(args):
    repos = CONFIG["repositories"]
    this, other = repos[args.trigger], repos["frontend" if args.trigger == "backend" else "backend"]
    other_side = "frontend" if args.trigger == "backend" else "backend"
    prs = [p for p in github(f"/repos/{this}/commits/{args.sha}/pulls")
           if p.get("merged_at") and p["base"]["ref"] == "development"]
    out = {"trigger": args.trigger, "status": "unpaired", "branch": None}
    if prs:
        pr = next((p for p in prs if p.get("merge_commit_sha") == args.sha), prs[0])
        branch = pr["head"]["ref"]
        out.update(branch=branch, **{f"{args.trigger}_pr": {"number": pr["number"], "head_sha": pr["head"]["sha"]}})
        owner = other.split("/")[0]
        matches = github(f"/repos/{other}/pulls?state=all&base=development&head={urllib.parse.quote(f'{owner}:{branch}')}")
        if matches:
            twin = matches[0]
            out[f"{other_side}_pr"] = {"number": twin["number"], "head_sha": twin["head"]["sha"]}
            # The pair's CI (ems-frontend e2e) ran these two heads together.
            out["tested"] = {f"{args.trigger}": pr["head"]["sha"], other_side: twin["head"]["sha"]}
            if not twin.get("merged_at"):
                out.update(status="hold", reason=f"paired {other_side} PR #{twin['number']} ({branch}) is not merged yet; "
                                                  "the release waits for it rather than pairing with an untested build")
            else:
                cmp = github(f"/repos/{other}/compare/{twin['merge_commit_sha']}...{args.candidate}")
                if cmp["status"] in ("ahead", "identical"):
                    out.update(status="paired")
                else:
                    out.update(status="hold", reason=f"the {other_side} image ({args.candidate[:12]}) predates the paired merge "
                                                     f"{twin['merge_commit_sha'][:12]}; waiting for its release build")
    print(json.dumps(out, indent=2))
    if args.github_output:
        with open(args.github_output, "a") as f:
            f.write(f"status={out['status']}\n")


# --- manifest --------------------------------------------------------------------------------
CONTRACT_MARK = re.compile(r"^\s*(--|//)\s*ems:contract\b", re.M)


def _version(v):
    return tuple(int(x) for x in str(v).split("."))


def schemas(sha):
    """Per migrating service at the backend SHA: the highest Flyway version (SQL and Java
    migrations, db/migration under src/main/resources and src/main/java) and the highest
    *contract* migration, one marked `-- ems:contract` (or `// ems:contract`) in its first lines:
    a migration that drops or changes what an older release reads (docs/postgres.md)."""
    result = {}
    for image, info in backend_images().items():
        if not info.get("migrates"):
            continue
        found = []
        for path in ("src/main/resources/db/migration", "src/main/java/db/migration"):
            try:
                names = git("ls-tree", "--name-only", f"{sha}:{info['module']}/{path}").split()
            except subprocess.CalledProcessError:
                continue
            for n in names:
                m = re.match(r"V([0-9_]+)__", n)
                if m:
                    head = "\n".join(git("show", f"{sha}:{info['module']}/{path}/{n}").splitlines()[:15])
                    found.append((_version(m.group(1).replace("_", ".")), m.group(1).replace("_", "."), bool(CONTRACT_MARK.search(head))))
        found.sort()
        contracts = [v for _, v, c in found if c]
        result[image] = {"flyway": found[-1][1] if found else None, "migrations": len(found),
                         "contract": contracts[-1] if contracts else None}
    return result


def assemble(args):
    pairing = json.loads(Path(args.pairing).read_text()) if args.pairing else {"status": "unpaired"}
    if pairing.get("status") == "hold":
        die(f"paired change not ready: {pairing.get('reason')}")
    backend_sha = git("rev-parse", args.backend_sha).strip()
    built = {}
    for f in sorted(Path(args.built).glob("*.json")) if args.built else []:
        rec = json.loads(f.read_text())
        built[rec["image"]] = rec
    images = {}
    for image, info in CONFIG["images"].items():
        repo_name = CONFIG["repositories"][info["repository"]]
        if info["repository"] == "frontend":
            m = DIGEST.match(args.frontend_ref)
            if not m:
                die(f"--frontend-ref must be pinned by digest: {args.frontend_ref}")
            found = resolve(args.frontend_ref)
            if not found:
                die(f"frontend image {args.frontend_ref} is not in the registry")
            source = found[2].get(REVISION)
            if args.frontend_sha and source != args.frontend_sha:
                die(f"frontend image {m['digest'][:19]} was built from {source}, not {args.frontend_sha}")
            images[image] = {"image": args.frontend_ref, "digest": m["digest"], "built": "frontend release",
                             "source": {"repository": repo_name, "sha": source}}
        elif image in built:
            rec = built[image]
            if rec["source"] != backend_sha:
                die(f"{image} was built from {rec['source']}, not {backend_sha}")
            images[image] = {"image": rec["ref"], "digest": DIGEST.match(rec["ref"])["digest"], "built": "this release",
                             "source": {"repository": repo_name, "sha": backend_sha}}
        else:
            # Not rebuilt: the image published from development, provided its inputs are exactly
            # this SHA's (same module and shared-module sources), so the pairing stays exact.
            found = resolve(f"{registry()}/{image}:development")
            if not found:
                die(f"{image}: not rebuilt and no image published from development")
            repo, digest, labels = found
            source = labels.get(REVISION)
            if not source or not is_ancestor(source, backend_sha) or changed_since(source, backend_sha, inputs(image)):
                die(f"{image}: the published image ({source and source[:12]}) does not match {backend_sha[:12]}; rebuild it")
            images[image] = {"image": f"{repo}@{digest}", "digest": digest, "built": "carried over",
                             "source": {"repository": repo_name, "sha": source}}
    frontend_sha = images["ems-frontend"]["source"]["sha"]
    evidence = {}
    for item in args.evidence or []:
        name, _, path = item.partition("=")
        evidence[name] = json.loads(Path(path).read_text())
    manifest = {
        "schema": SCHEMA,
        "release": f"{backend_sha[:12]}-{frontend_sha[:12]}",
        "created": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "trigger": {k: v for k, v in {"run": os.environ.get("RELEASE_RUN_URL"), "event": os.environ.get("RELEASE_EVENT")}.items() if v},
        "backend": {"repository": CONFIG["repositories"]["backend"], "sha": backend_sha},
        "frontend": {"repository": CONFIG["repositories"]["frontend"], "sha": frontend_sha},
        "pairing": pairing,
        "images": images,
        "schemas": schemas(backend_sha),
        "evidence": evidence,
    }
    problems = check(manifest)
    if problems:
        die("assembled manifest is invalid:\n  " + "\n  ".join(problems))
    Path(args.out).write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"release {manifest['release']}: " + ", ".join(f"{i} {e['built']}" for i, e in images.items()), file=sys.stderr)


def record(args):
    """After a push: the build record of one image, digest read back from the registry."""
    found = resolve(args.ref)
    if not found:
        die(f"{args.ref} is not in the registry")
    repo, digest, labels = found
    if labels.get(REVISION) != args.sha:
        die(f"{args.ref} carries revision {labels.get(REVISION)}, expected {args.sha}")
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    rec = {"image": args.image, "ref": f"{repo}@{digest}", "source": args.sha}
    (out / f"{args.image}.json").write_text(json.dumps(rec) + "\n")
    print(rec["ref"])


def baseline(args):
    found = {}
    for report in args.reports:
        data = json.loads(Path(report).read_text())
        image = data.get("ArtifactName", report)
        for result in data.get("Results") or []:
            for v in result.get("Vulnerabilities") or []:
                purl = (v.get("PkgIdentifier") or {}).get("PURL")
                key = (v["VulnerabilityID"], purl or v["PkgName"])
                e = found.setdefault(key, {"v": v, "images": set()})
                e["images"].add(Path(image.split("@")[0].split(":")[0]).name)
    entries = []
    for (vid, pkg), e in sorted(found.items()):
        v = e["v"]
        entry = {"id": vid}
        if pkg.startswith("pkg:"):
            entry["purls"] = [pkg]
        entry["statement"] = (f"{v['Severity']} {v['PkgName']} {v.get('InstalledVersion')} (fixed in {v.get('FixedVersion')}); "
                              f"in {', '.join(sorted(e['images']))}")
        entry["expired_at"] = datetime.date.fromisoformat(args.expires)
        entries.append(entry)
    today = datetime.date.today().isoformat()
    header = (f"# Trivy scan baseline (docs/cd.md), written {today} by `release.py baseline`: fixable HIGH/CRITICAL\n"
              f"# findings present when the release gate was introduced. Accepted until {args.expires}; after that\n"
              "# they fail the build like any new finding. Fix them by upgrading the base image or dependency;\n"
              "# do not extend the date without a recorded reason.\n")
    Path(args.out).write_text(header + yaml.safe_dump({"vulnerabilities": entries}, sort_keys=False, width=200))
    print(f"{len(entries)} findings baselined until {args.expires}", file=sys.stderr)


def check(manifest):
    problems = []
    if manifest.get("schema") != SCHEMA:
        problems.append(f"schema is not {SCHEMA}")
    for side in ("backend", "frontend"):
        if not SHA.match(str((manifest.get(side) or {}).get("sha"))):
            problems.append(f"{side}.sha is not a full commit SHA")
    images = manifest.get("images") or {}
    for image, info in CONFIG["images"].items():
        entry = images.get(image)
        if not entry:
            problems.append(f"{image}: missing")
            continue
        m = DIGEST.match(entry.get("image", ""))
        if not m or m["digest"] != entry.get("digest"):
            problems.append(f"{image}: not pinned by digest ({entry.get('image')})")
        if not SHA.match(str((entry.get("source") or {}).get("sha"))):
            problems.append(f"{image}: no source SHA")
        side = info["repository"]
        if side == "frontend" and entry["source"]["sha"] != manifest["frontend"]["sha"]:
            problems.append(f"{image}: source differs from frontend.sha")
    for extra in set(images) - set(CONFIG["images"]):
        problems.append(f"{extra}: not a deployable image (images.yaml)")
    if (manifest.get("pairing") or {}).get("status") == "hold":
        problems.append("pairing is on hold")
    return problems


def load(path):
    manifest = json.loads(Path(path).read_text())
    problems = check(manifest)
    if problems:
        die(f"{path} is not a valid release manifest:\n  " + "\n  ".join(problems))
    return manifest


def validate(args):
    m = load(args.manifest)
    print(f"OK  release {m['release']}: backend {m['backend']['sha'][:12]}, frontend {m['frontend']['sha'][:12]}, "
          f"{len(m['images'])} images pinned by digest")


def render(args):
    m = load(args.manifest)
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    overlay = Path(args.overlay).resolve()
    # Pin the images under the names the overlay renders them with (its own registry mappings),
    # so the result is exact whichever layers sit underneath.
    rendered = subprocess.run(["kubectl", "kustomize", str(overlay)], capture_output=True, text=True)
    if rendered.returncode != 0:
        die(f"{overlay} does not render: {rendered.stderr.strip()}")
    names = {}
    for d in yaml.safe_load_all(rendered.stdout):
        if d and d["kind"] == "Deployment":
            for c in d["spec"]["template"]["spec"]["containers"]:
                if c["name"] == d["metadata"]["name"]:
                    names[c["name"]] = re.sub(r"(@sha256:[0-9a-f]+|:[^/:@]+)$", "", c["image"])
    missing = sorted(set(m["images"]) - set(names))
    if missing:
        die(f"{overlay} has no Deployment for: {', '.join(missing)}")
    kustomization = {
        "apiVersion": "kustomize.config.k8s.io/v1beta1",
        "kind": "Kustomization",
        "resources": [os.path.relpath(overlay, out.resolve())],
        "images": [{"name": names[image], "newName": DIGEST.match(e["image"])["repo"], "digest": e["digest"]}
                   for image, e in sorted(m["images"].items())],
    }
    (out / "kustomization.yaml").write_text(
        f"# Release {m['release']}: rendered by deploy/release/release.py; do not edit.\n"
        + yaml.safe_dump(kustomization, sort_keys=False))
    print(out / "kustomization.yaml")


def hold(args):
    live = {d["metadata"]["name"]: {c["name"]: c["image"] for c in d["spec"]["template"]["spec"]["containers"]}
            for d in json.loads(Path(args.live).read_text()).get("items", [])}
    later = {i for i, info in CONFIG["images"].items() if info["wave"] > args.wave}
    docs = [d for d in yaml.safe_load_all(Path(args.rendered).read_text()) if d]
    for d in docs:
        name = d["metadata"]["name"]
        if d["kind"] == "Deployment" and name in later and name in live:
            for c in d["spec"]["template"]["spec"]["containers"]:
                c["image"] = live[name].get(c["name"], c["image"])
    sys.stdout.write(yaml.safe_dump_all(docs, sort_keys=False))


ADMIN_KINDS = {"Namespace", "ResourceQuota", "LimitRange"}


def objects(args):
    text = sys.stdin.read() if args.file == "-" else Path(args.file).read_text()
    docs = [d for d in yaml.safe_load_all(text) if d and ((d["kind"] in ADMIN_KINDS) == args.admin)]
    sys.stdout.write(yaml.safe_dump_all(docs, sort_keys=False))


def wave(args):
    load(args.manifest)
    for image, info in CONFIG["images"].items():
        if info["wave"] == args.n:
            print(image)


# --- promotion (staging) ---------------------------------------------------------------------
RELEASE_WORKFLOW = ".github/workflows/release.yml"
FRONTEND_IGNORED = re.compile(r"^(docs/|e2e/|\.github/|README|AGENTS|CLAUDE|.*\.md$)")


def github_zip(path):
    """An artifact download: GitHub answers with a redirect to storage that must not get the token."""
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com").rstrip("/")

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None

    req = urllib.request.Request(f"{api}{path}", headers={"Accept": "application/vnd.github+json"})
    if os.environ.get("GITHUB_TOKEN"):
        req.add_header("Authorization", f"Bearer {os.environ['GITHUB_TOKEN']}")
    try:
        resp = urllib.request.build_opener(NoRedirect).open(req, timeout=60)
    except urllib.error.HTTPError as e:
        if e.code not in (301, 302, 303, 307, 308):
            raise
        resp = urllib.request.urlopen(e.headers["Location"], timeout=120)
    return zipfile.ZipFile(io.BytesIO(resp.read()))


def frontend_contains(sha, branch):
    """(contained, image-relevant files changed on the branch since sha) in the frontend repository."""
    cmp = github(f"/repos/{CONFIG['repositories']['frontend']}/compare/{sha}...{urllib.parse.quote(branch)}")
    if cmp["status"] not in ("ahead", "identical"):
        return False, []
    return True, [f["filename"] for f in cmp.get("files") or [] if not FRONTEND_IGNORED.match(f["filename"])]


def release_runs(run_id=None):
    backend = CONFIG["repositories"]["backend"]
    if run_id:
        return [github(f"/repos/{backend}/actions/runs/{run_id}")]
    wf = Path(RELEASE_WORKFLOW).name
    return github(f"/repos/{backend}/actions/workflows/{wf}/runs?branch=development&status=success&per_page=50")["workflow_runs"]


def run_manifest(run):
    backend = CONFIG["repositories"]["backend"]
    arts = [a for a in github(f"/repos/{backend}/actions/runs/{run['id']}/artifacts")["artifacts"]
            if a["name"] == "release-manifest" and not a.get("expired")]
    if not arts:
        return None, None
    with github_zip(f"/repos/{backend}/actions/artifacts/{arts[0]['id']}/zip") as z:
        raw = z.read("release-manifest.json")
    return raw, arts[0]


def select(args):
    head = git("rev-parse", args.head).strip()
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    result = {"status": "hold", "head": head, "frontend_branch": args.frontend_branch}
    for run in release_runs(args.run):
        if run.get("conclusion") != "success":
            result["reason"] = f"run {run['id']} did not succeed ({run.get('conclusion')})"
            break
        raw, artifact = run_manifest(run)
        if raw is None:
            if args.run:
                result["reason"] = f"run {run['id']} has no release-manifest artifact (expired or never written)"
                break
            continue
        m = json.loads(raw)
        bsha, fsha = m["backend"]["sha"], m["frontend"]["sha"]
        if not is_ancestor(bsha, head):
            if args.run:
                result["reason"] = f"release {m['release']}: backend {bsha[:12]} is not merged into this branch yet"
                break
            continue
        contained, front_changes = frontend_contains(fsha, args.frontend_branch)
        if not contained:
            # Newest backend release, but the frontend half is not on staging yet: wait for its merge.
            result["reason"] = (f"release {m['release']}: frontend {fsha[:12]} is not merged into the frontend's "
                                f"{args.frontend_branch} yet; the promotion waits for that merge")
            break
        back_changes = sorted({f for i in backend_images() for f in changed_since(bsha, head, inputs(i))})
        if back_changes or front_changes:
            which = (back_changes and f"backend {back_changes[0]}") or f"frontend {front_changes[0]}"
            result["reason"] = (f"release {m['release']} is the newest successful development release in both branches, "
                                f"but they carry image changes it does not have (e.g. {which}); "
                                "promote once development has a successful release of them")
            break
        source = {"run_id": run["id"], "run_url": run["html_url"], "head_sha": run["head_sha"], "event": run["event"],
                  "branch": run["head_branch"], "workflow": run.get("path"), "repository": run["repository"]["full_name"],
                  "created_at": run["created_at"], "artifact_id": artifact["id"],
                  "manifest_sha256": hashlib.sha256(raw).hexdigest()}
        (out / "release-manifest.json").write_bytes(raw)
        (out / "source.json").write_text(json.dumps(source, indent=2) + "\n")
        result.update(status="ready", release=m["release"], source=source)
        break
    else:
        result["reason"] = "no successful development release whose backend is merged into this branch"
    print(json.dumps(result, indent=2))
    if args.github_output:
        with open(args.github_output, "a") as f:
            f.write(f"status={result['status']}\nrelease={result.get('release', '')}\n")
            f.write(f"reason={result.get('reason', '')}\n")
    if result["status"] == "hold" and args.require:
        die(f"hold: {result['reason']}")


def provenance(args):
    raw = Path(args.manifest).read_bytes()
    m = load(args.manifest)
    src = json.loads(Path(args.source).read_text())
    backend = CONFIG["repositories"]["backend"]
    run = github(f"/repos/{backend}/actions/runs/{src['run_id']}")
    problems, ok = [], []

    def expect(cond, good, bad):
        (ok if cond else problems).append(good if cond else bad)

    expect(hashlib.sha256(raw).hexdigest() == src["manifest_sha256"], "manifest is the downloaded artifact",
           "manifest differs from the artifact that was selected")
    expect(run.get("conclusion") == "success", f"source run {run['id']} succeeded", f"source run {run['id']} is {run.get('conclusion')}")
    expect(run.get("path") == RELEASE_WORKFLOW, f"produced by {RELEASE_WORKFLOW}", f"produced by {run.get('path')}")
    expect(run["repository"]["full_name"] == backend, f"in {backend}", f"in {run['repository']['full_name']}")
    expect(run.get("head_branch") == "development", "on development", f"on {run.get('head_branch')}")
    expect(run.get("event") in ("push", "workflow_dispatch"), f"triggered by {run.get('event')}", f"triggered by {run.get('event')}")
    expect(run.get("head_sha") == m["backend"]["sha"], f"run built backend {m['backend']['sha'][:12]}",
           f"run built {run.get('head_sha')}, the manifest names {m['backend']['sha']}")
    expect((m.get("trigger") or {}).get("run") == run["html_url"], "manifest names this run",
           f"manifest names run {(m.get('trigger') or {}).get('run')}")
    c = (m.get("evidence") or {}).get("contracts") or {}
    expect(c.get("result") == "passed" and c.get("backend") == m["backend"]["sha"] and c.get("frontend") == m["frontend"]["sha"],
           "contracts passed for exactly this backend/frontend pair",
           f"contract evidence does not cover this pair: {json.dumps(c)}")
    for image, e in sorted(m["images"].items()):
        found = resolve(e["image"])
        expect(bool(found) and found[1] == e["digest"] and found[2].get(REVISION) == e["source"]["sha"],
               f"{image}: {e['digest'][:19]} in the registry, built from {e['source']['sha'][:12]}",
               f"{image}: {e['image']} is missing or not built from {e['source']['sha']}"
               + (f" (label {found[2].get(REVISION)})" if found else ""))
    for line in ok:
        print(f"OK    {line}")
    for line in problems:
        print(f"FAIL  {line}")
    if problems:
        die(f"provenance of release {m['release']} not established ({len(problems)} problem(s))")
    print(f"provenance of release {m['release']}: {len(ok)} checks passed")


def highwater_of(schema, manifest):
    out = {k: dict(v) for k, v in (schema or {}).items()}
    for svc, s in (manifest.get("schemas") or {}).items():
        cur = out.setdefault(svc, {"flyway": None, "contract": None})
        for key in ("flyway", "contract"):
            if s.get(key) and (not cur.get(key) or _version(s[key]) > _version(cur[key])):
                cur[key] = s[key]
    return out


def highwater(args):
    schema = json.loads(Path(args.schema).read_text()) if args.schema and Path(args.schema).stat().st_size else {}
    print(json.dumps(highwater_of(schema, load(args.manifest)), indent=2, sort_keys=True))


def compat(args):
    m = load(args.manifest)
    schema = json.loads(Path(args.schema).read_text()) if Path(args.schema).stat().st_size else {}
    blocked = []
    for svc, applied in sorted(schema.items()):
        mine = (m.get("schemas") or {}).get(svc) or {}
        contract = applied.get("contract")
        if contract and (not mine.get("flyway") or _version(contract) > _version(mine["flyway"])):
            blocked.append(f"{svc}: contract migration V{contract} is applied; release {m['release']} only knows "
                           f"up to V{mine.get('flyway')} and may read what it removed")
    if blocked:
        print("ROLLBACK BLOCKED: the schema is incompatible with release " + m["release"])
        for b in blocked:
            print(f"  {b}")
        print("Forward fix: Flyway runs forward only (docs/postgres.md). Revert or fix the faulty change on a")
        print("branch into development, let its release succeed there, then promote it (merge development into")
        print("staging). If an older release's code is what you need, revert its changes as a new commit: the")
        print("new release keeps the newer schema and runs the older behaviour.")
        sys.exit(3)
    print(f"compatible: release {m['release']} can run on this schema (no newer contract migration applied)")


def main(argv):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("plan"); s.add_argument("--head", default="HEAD"); s.add_argument("--all", action="store_true")
    s.add_argument("--github-output"); s.set_defaults(fn=plan)
    s = sub.add_parser("resolve"); s.add_argument("ref")
    s.set_defaults(fn=lambda a: print(json.dumps(dict(zip(("repository", "digest", "labels"), resolve(a.ref) or ())), indent=2)))
    s = sub.add_parser("pair"); s.add_argument("--trigger", choices=["backend", "frontend"], required=True)
    s.add_argument("--sha", required=True); s.add_argument("--candidate", required=True); s.add_argument("--github-output")
    s.set_defaults(fn=pair)
    s = sub.add_parser("record"); s.add_argument("image"); s.add_argument("ref"); s.add_argument("--sha", required=True)
    s.add_argument("--out-dir", required=True); s.set_defaults(fn=record)
    s = sub.add_parser("assemble"); s.add_argument("--backend-sha", default="HEAD"); s.add_argument("--frontend-ref", required=True)
    s.add_argument("--frontend-sha"); s.add_argument("--built"); s.add_argument("--pairing")
    s.add_argument("--evidence", action="append"); s.add_argument("--out", required=True); s.set_defaults(fn=assemble)
    s = sub.add_parser("baseline"); s.add_argument("reports", nargs="+"); s.add_argument("--expires", required=True)
    s.add_argument("--out", required=True); s.set_defaults(fn=baseline)
    s = sub.add_parser("validate"); s.add_argument("manifest"); s.set_defaults(fn=validate)
    s = sub.add_parser("render"); s.add_argument("manifest"); s.add_argument("out_dir")
    s.add_argument("--overlay", default=str(REPO / "deploy/k8s/overlays/development")); s.set_defaults(fn=render)
    s = sub.add_parser("hold"); s.add_argument("rendered"); s.add_argument("live"); s.add_argument("--wave", type=int, required=True)
    s.set_defaults(fn=hold)
    s = sub.add_parser("objects"); g = s.add_mutually_exclusive_group(required=True)
    g.add_argument("--admin", action="store_true"); g.add_argument("--deploy", action="store_true")
    s.add_argument("file"); s.set_defaults(fn=objects)
    s = sub.add_parser("wave"); s.add_argument("manifest"); s.add_argument("n", type=int); s.set_defaults(fn=wave)
    s = sub.add_parser("select"); s.add_argument("--head", default="HEAD"); s.add_argument("--frontend-branch", required=True)
    s.add_argument("--run"); s.add_argument("--out-dir", required=True); s.add_argument("--github-output")
    s.add_argument("--require", action="store_true", help="exit non-zero on hold"); s.set_defaults(fn=select)
    s = sub.add_parser("provenance"); s.add_argument("manifest"); s.add_argument("source"); s.set_defaults(fn=provenance)
    s = sub.add_parser("compat"); s.add_argument("manifest"); s.add_argument("--schema", required=True); s.set_defaults(fn=compat)
    s = sub.add_parser("highwater"); s.add_argument("schema", nargs="?"); s.add_argument("manifest")
    s.set_defaults(fn=highwater)
    s = sub.add_parser("schemas"); s.add_argument("--sha", default="HEAD")
    s.set_defaults(fn=lambda a: print(json.dumps(schemas(git("rev-parse", a.sha).strip()), indent=2)))
    args = p.parse_args(argv)
    args.fn(args)


if __name__ == "__main__":
    main(sys.argv[1:])
