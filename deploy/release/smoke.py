#!/usr/bin/env python3
"""Post-rollout smoke test of one EMS release (docs/cd.md).

    smoke.py MANIFEST --namespace NS --base-url https://HOST [--resolve HOST:PORT:IP] [--cacert FILE]

1. What runs is the release: every Deployment's image is the manifest's digest, and every ready
   pod's container runs exactly that digest (kubectl, current context).
2. The real browser path, frontend BFF -> api-gateway -> identity-service, with the session
   cookies the browser would hold: /healthz, an anonymous /api/auth/me is 401, then with the
   smoke account (EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD) login sets Secure HttpOnly SameSite=Lax
   access/refresh cookies, /me answers for that account, refresh rotates the refresh cookie,
   logout clears both and the spent refresh token no longer works.
3. --ops (staging, production): every Deployment fully rolled out with no restarts; signed in,
   /dashboard and /profile render while an anonymous visitor is sent to /auth; every
   /_next/static asset those pages reference is served (several tries, so every replica is
   asked) and cached as immutable: a replica on another frontend build fails it.

Cookies are carried by hand rather than by a cookie jar, so the test sees and checks every
Set-Cookie attribute. Credentials are read from the environment and never printed.
Exits 1 on the first failed group, after printing every check.
"""
import argparse
import json
import os
import re
import subprocess
import sys
from http.cookies import SimpleCookie
from pathlib import Path

RESULTS = []


def check(ok, what, detail=""):
    RESULTS.append(ok)
    print(f"{'PASS' if ok else 'FAIL'}  {what}{f'  ({detail})' if detail else ''}", flush=True)
    return ok


def kubectl_json(*args):
    out = subprocess.run(["kubectl", *args, "-o", "json"], capture_output=True, text=True)
    return json.loads(out.stdout) if out.returncode == 0 else None


def check_images(manifest, namespace):
    for name, entry in manifest["images"].items():
        dep = kubectl_json("-n", namespace, "get", "deployment", name)
        if not dep:
            check(False, f"{name}: Deployment exists")
            continue
        spec = {c["name"]: c["image"] for c in dep["spec"]["template"]["spec"]["containers"]}
        if not check(spec.get(name) == entry["image"], f"{name}: Deployment runs the release image",
                     entry["digest"][:19] if spec.get(name) == entry["image"] else f"spec has {spec.get(name)}"):
            continue
        selector = ",".join(f"{k}={v}" for k, v in dep["spec"]["selector"]["matchLabels"].items())
        pods = (kubectl_json("-n", namespace, "get", "pods", "-l", selector) or {"items": []})["items"]
        running = [cs for p in pods if not p["metadata"].get("deletionTimestamp")
                   for cs in p.get("status", {}).get("containerStatuses", []) if cs["name"] == name and cs.get("ready")]
        if dep["spec"].get("replicas", 1) == 0:
            check(True, f"{name}: scaled to 0 here; spec pinned to the release digest")
            continue
        wrong = [cs["imageID"] for cs in running if not cs.get("imageID", "").endswith(entry["digest"])]
        check(bool(running) and not wrong, f"{name}: every ready pod runs {entry['digest'][:19]}",
              f"{len(running)} ready" if not wrong else f"other image: {wrong[0]}")


class Http:
    def __init__(self, base, resolve, cacert):
        self.base, self.resolve, self.cacert = base.rstrip("/"), resolve, cacert

    def __call__(self, method, path, cookies=None, body=None):
        cmd = ["curl", "-sS", "-X", method, "-D", "-", "-o", "/dev/stderr", "--max-time", "30"]
        if self.resolve:
            cmd += ["--resolve", self.resolve]
        if self.cacert:
            cmd += ["--cacert", self.cacert]
        if cookies:
            cmd += ["-H", "Cookie: " + "; ".join(f"{k}={v}" for k, v in cookies.items())]
        if body is not None:
            cmd += ["-H", "Content-Type: application/json", "--data-binary", "@-"]
        cmd.append(self.base + path)
        # Bodies may be binary (fonts, images among the static assets): decode leniently.
        out = subprocess.run(cmd, input=json.dumps(body) if body is not None else None, capture_output=True,
                             text=True, encoding="utf-8", errors="replace")
        if out.returncode != 0:
            return 0, {}, out.stderr.strip()[-200:]
        head = out.stdout.replace("\r", "").strip().split("\n\n")[-1].split("\n")
        status = int(head[0].split()[1])
        set_cookies = {}
        self.last_headers = {}
        for line in head[1:]:
            k0, _, v0 = line.partition(":")
            self.last_headers[k0.strip().lower()] = v0.strip()
            k, _, v = line.partition(":")
            if k.lower() == "set-cookie":
                c = SimpleCookie()
                c.load(v.strip())
                for name, morsel in c.items():
                    raw = v.lower()
                    set_cookies[name] = {"value": morsel.value, "httponly": "httponly" in raw, "secure": "secure" in raw,
                                         "samesite": morsel["samesite"].lower(), "path": morsel["path"],
                                         "max_age": morsel["max-age"]}
        return status, set_cookies, out.stderr


ASSET = re.compile(r"""/_next/static/[^"'\s)<>\\]+""")


def check_assets(http, pages, rounds=3):
    """Every /_next/static asset the rendered pages reference is served, immutable, on every try:
    a replica still running another build (a stuck or partial rollout) answers 404."""
    assets = sorted({a.replace("&amp;", "&") for html in pages.values() for a in ASSET.findall(html or "")})[:60]
    if not check(bool(assets), f"the rendered pages ({', '.join(pages)}) reference {len(assets)} static assets", "" if assets else "none found"):
        return
    bad, mutable = [], []
    for a in assets:
        for _ in range(rounds):
            status, _, _ = http("GET", a)
            if status != 200:
                bad.append(f"{a} {status}")
                break
        if "immutable" not in getattr(http, "last_headers", {}).get("cache-control", ""):
            mutable.append(a)
    check(not bad, f"all {len(assets)} static assets served on {rounds} tries each (same build on every replica)", "; ".join(bad[:5]))
    check(not mutable, "static assets are cached as immutable", "; ".join(mutable[:3]))


def check_navigation(http, jar):
    """Server-rendered navigation with the session: protected pages render for it and send an
    anonymous visitor to the sign-in page."""
    pages = {}
    for path in ("/dashboard", "/profile"):
        status, _, body = http("GET", path, cookies=jar)
        check(status == 200, f"signed in, {path} renders", status)
        pages[path] = body
        status, _, _ = http("GET", path)
        where = getattr(http, "last_headers", {}).get("location", "")
        check(status in (302, 303, 307, 308) and "/auth" in where, f"anonymous, {path} redirects to sign-in", f"{status} {where}")
    return pages


def check_session(http, email, password, anonymous_only=False, navigation=False):
    status, _, _ = http("GET", "/healthz")
    if not check(status == 200, "frontend /healthz over HTTPS", status):
        return
    status, _, _ = http("GET", "/api/auth/me")
    check(status == 401, "anonymous /api/auth/me is refused", status)
    # identity answers an unknown account with 400 and a wrong password with 401; either way the
    # BFF must pass the refusal on and set no session cookie. A 5xx means it never got an answer.
    status, set_cookies, _ = http("POST", "/api/auth/login", body={"email": "smoke-nobody@ems.invalid", "password": "not-a-password"})
    leaked = [c.split("=", 1)[0] for c in set_cookies if c.split("=", 1)[0] in ("access_token", "refresh_token") and "max-age=0" not in c.lower()]
    check(status in (400, 401) and not leaked, "a wrong login through the BFF reaches identity, is refused and sets no session cookie",
          f"{status}" + (f", set {', '.join(leaked)}" if leaked else ""))
    if anonymous_only:
        print("SKIP  signed-in checks (--anonymous-only: first release, no smoke account yet)")
        return
    if not (email and password):
        check(False, "smoke account", "EMS_SMOKE_EMAIL / EMS_SMOKE_PASSWORD are not set")
        return
    status, set_cookies, _ = http("POST", "/api/auth/login", body={"email": email, "password": password})
    names = {"access_token", "refresh_token"}
    flags = all(set_cookies.get(n, {}).get(f) for n in names for f in ("httponly", "secure")) and \
        all(set_cookies.get(n, {}).get("samesite") == "lax" and set_cookies.get(n, {}).get("path") == "/" for n in names)
    if not check(status == 200 and names <= set(set_cookies) and flags,
                 "login through the BFF sets Secure HttpOnly SameSite=Lax session cookies", f"HTTP {status}"):
        return
    jar = {n: set_cookies[n]["value"] for n in names}
    status, _, body = http("GET", "/api/auth/me", cookies=jar)
    who = ""
    try:
        who = json.loads(body).get("email", "")
    except ValueError:
        pass
    check(status == 200 and who.lower() == email.lower(), "/api/auth/me answers for the smoke account", status)
    old_refresh = jar["refresh_token"]
    status, set_cookies, _ = http("POST", "/api/auth/refresh", cookies=jar)
    rotated = set_cookies.get("refresh_token", {}).get("value")
    check(status == 200 and rotated and rotated != old_refresh, "refresh rotates the refresh cookie", status)
    jar.update({n: c["value"] for n, c in set_cookies.items() if n in names})
    status, _, _ = http("GET", "/api/auth/me", cookies=jar)
    check(status == 200, "/api/auth/me with the refreshed session", status)
    if navigation:
        pages = check_navigation(http, jar)
        status, _, body = http("GET", "/auth")
        pages["/auth"] = body
        check_assets(http, pages)
    status, set_cookies, _ = http("POST", "/api/auth/logout", cookies=jar)
    cleared = all(set_cookies.get(n, {}).get("max_age") == "0" for n in names)
    check(200 <= status < 300 and cleared, "logout clears both cookies", status)
    status, _, _ = http("POST", "/api/auth/refresh", cookies={"refresh_token": jar["refresh_token"]})
    check(status == 401, "the logged-out refresh token is refused", status)


def check_operations(manifest, namespace, http):
    """The small operational suite (staging): every Deployment fully rolled out and available,
    no container restarted, and the server-rendered sign-in page served."""
    for name in manifest["images"]:
        dep = kubectl_json("-n", namespace, "get", "deployment", name)
        if not dep:
            check(False, f"{name}: Deployment exists")
            continue
        st, want = dep.get("status", {}), dep["spec"].get("replicas", 1)
        check(st.get("updatedReplicas", 0) == want and st.get("availableReplicas", 0) == want and not st.get("unavailableReplicas"),
              f"{name}: {want} replica(s) updated and available", f"updated {st.get('updatedReplicas', 0)}, available {st.get('availableReplicas', 0)}")
        selector = ",".join(f"{k}={v}" for k, v in dep["spec"]["selector"]["matchLabels"].items())
        pods = (kubectl_json("-n", namespace, "get", "pods", "-l", selector) or {"items": []})["items"]
        restarts = {p["metadata"]["name"]: sum(c.get("restartCount", 0) for c in p.get("status", {}).get("containerStatuses", []))
                    for p in pods}
        bad = {k: v for k, v in restarts.items() if v}
        check(not bad, f"{name}: no container restarted", ", ".join(f"{k} restarted {v}x" for k, v in bad.items()))
    status, _, body = http("GET", "/auth")
    check(status == 200 and "<html" in (body or "").lower(), "the sign-in page renders (GET /auth)", status)
    return body


def main(argv):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("manifest")
    p.add_argument("--namespace", required=True)
    p.add_argument("--base-url", required=True)
    p.add_argument("--resolve")
    p.add_argument("--cacert")
    p.add_argument("--skip-images", action="store_true")
    p.add_argument("--anonymous-only", action="store_true")
    p.add_argument("--ops", action="store_true",
                   help="also the operational checks: rollout state, restarts, signed-in navigation, static assets")
    args = p.parse_args(argv)
    manifest = json.loads(Path(args.manifest).read_text())
    print(f"smoke: release {manifest['release']} in {args.namespace} via {args.base_url}")
    if not args.skip_images:
        check_images(manifest, args.namespace)
    http = Http(args.base_url, args.resolve, args.cacert)
    check_session(http, os.environ.get("EMS_SMOKE_EMAIL"), os.environ.get("EMS_SMOKE_PASSWORD"), args.anonymous_only,
                  navigation=args.ops)
    if args.ops:
        auth = check_operations(manifest, args.namespace, http)
        if args.anonymous_only:
            check_assets(http, {"/auth": auth})
    failed = RESULTS.count(False)
    print(f"smoke: {len(RESULTS) - failed} passed, {failed} failed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main(sys.argv[1:])
