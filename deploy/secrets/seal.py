#!/usr/bin/env python3
"""Seal EMS Secrets for one environment (docs/secrets.md).

    seal.py template   ENV                       list the value files `seal` expects
    seal.py fetch-cert ENV --context CTX         store that cluster's sealing certificate
    seal.py seal       ENV NAME... --from DIR    seal values read from DIR/<name>/<key>
    seal.py capture    ENV NAME... --context CTX re-seal live in-cluster Secrets (recovery copy)
    seal.py jwt-keygen ENV --out DIR             new signing keypair in DIR, public key published
    seal.py jwks       ENV list | retire KID     inspect or shrink the published key set

Values never pass through this script's output, its arguments or a file inside the repository:
they are read from files outside it (or from the cluster) and handed to kubeseal on stdin. Only
SealedSecrets, the public sealing certificate and the public key set are written to
deploy/secrets/<env>/. Every SealedSecret uses strict scope: it decrypts only under its own name
and namespace.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CATALOGUE = HERE / "catalogue.yaml"
PINS = REPO / "deploy/platform/sealed-secrets/controller/versions.env"
CONTROLLER_NS = "kube-system"
CONTROLLER = "sealed-secrets-controller"
GENERATED = "# Maintained by deploy/secrets/seal.py. Lists what is sealed for this environment.\n"
# Labels the consuming operators require on their Secrets (docs/postgres.md, docs/rabbitmq.md).
EXTRA_LABELS = {
    "postgres": {"cnpg.io/reload": "true"},
    "rabbitmq": {"rabbitmq.com/topology-operator": "true"},
}


def die(message: str, code: int = 1) -> None:
    print(message, file=sys.stderr)
    sys.exit(code)


def load_catalogue() -> dict:
    return yaml.safe_load(CATALOGUE.read_text())


def entries(catalogue: dict, env: str) -> list[dict]:
    """Every catalogue Secret for env, with {svc} expanded and the namespace resolved."""
    namespaces = catalogue["environments"][env]
    out = []
    for item in catalogue["secrets"]:
        names = [item["name"].replace("{svc}", s) for s in catalogue["services"]] if "{svc}" in item["name"] else [item["name"]]
        for name in names:
            out.append({**item, "name": name, "ns_kind": item["namespace"], "namespace": namespaces[item["namespace"]],
                        "is_required": env in item.get("required", [])})
    return out


def entry(catalogue: dict, env: str, name: str) -> dict:
    for e in entries(catalogue, env):
        if e["name"] == name:
            return e
    die(f"{name} is not in deploy/secrets/catalogue.yaml; add it there first", 2)
    raise AssertionError


def env_dir(env: str) -> Path:
    # EMS_SEALED_ROOT lets a test harness keep its throwaway output out of deploy/secrets.
    return Path(os.environ.get("EMS_SEALED_ROOT") or HERE) / env


def cert_path(env: str) -> Path:
    return env_dir(env) / "sealing-cert.pem"


def pins() -> dict:
    values = {}
    for line in PINS.read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip()
    return values


def kubeseal() -> str:
    """The pinned kubeseal: $KUBESEAL, or a checksum-verified copy cached under ~/.cache/ems."""
    if os.environ.get("KUBESEAL"):
        return os.environ["KUBESEAL"]
    p = pins()
    version = p["SEALED_SECRETS_VERSION"]
    target = Path.home() / ".cache/ems/kubeseal" / version / "kubeseal"
    if target.exists():
        return str(target)
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        archive = Path(tmp) / "kubeseal.tar.gz"
        print(f"fetching kubeseal {version}", file=sys.stderr)
        with urllib.request.urlopen(p["KUBESEAL_URL"], timeout=60) as response, archive.open("wb") as f:
            shutil.copyfileobj(response, f)
        if hashlib.sha256(archive.read_bytes()).hexdigest() != p["KUBESEAL_SHA256"]:
            die("kubeseal download does not match its pinned sha256; refusing to use it")
        with tarfile.open(archive) as tar:
            member = tar.getmember("kubeseal")
            member.name = "kubeseal"
            tar.extract(member, tmp, filter="data")
        shutil.move(str(Path(tmp) / "kubeseal"), target)
    target.chmod(0o755)
    return str(target)


def kubectl(*args: str, context: str | None = None, stdin: bytes | None = None) -> bytes:
    cmd = ["kubectl", *(["--context", context] if context else []), *args]
    result = subprocess.run(cmd, input=stdin, capture_output=True)
    if result.returncode != 0:
        die(f"kubectl {' '.join(args[:3])} failed: {result.stderr.decode().strip()[:300]}")
    return result.stdout


def current_context() -> str:
    return subprocess.run(["kubectl", "config", "current-context"], capture_output=True, text=True).stdout.strip()


def require_context(context: str) -> None:
    """Sealing for the wrong cluster is the one mistake this tool cannot detect later."""
    known = subprocess.run(["kubectl", "config", "get-contexts", "-o", "name"], capture_output=True, text=True).stdout.split()
    if context not in known:
        die(f"kubectl context {context!r} not found (known: {', '.join(known) or 'none'})", 2)


def cert_summary(pem: bytes) -> str:
    out = subprocess.run(["openssl", "x509", "-noout", "-subject", "-enddate", "-fingerprint", "-sha256"],
                         input=pem, capture_output=True).stdout.decode()
    return " | ".join(line.strip() for line in out.splitlines())


def outside_repo(path: Path) -> Path:
    resolved = path.expanduser().resolve()
    if resolved == REPO or REPO in resolved.parents:
        die(f"{path} is inside the repository; keep secret values outside it", 2)
    return resolved


# --- sealing ---------------------------------------------------------------------------------

def seal_secret(env: str, item: dict, data: dict[str, bytes], labels: dict[str, str] | None = None) -> Path:
    cert = cert_path(env)
    if not cert.exists():
        die(f"no sealing certificate for {env}: run `seal.py fetch-cert {env} --context <its cluster>` first", 2)
    secret = {
        "apiVersion": "v1",
        "kind": "Secret",
        "metadata": {
            "name": item["name"],
            "namespace": item["namespace"],
            "labels": {"app.kubernetes.io/part-of": "ems", **EXTRA_LABELS.get(item["ns_kind"], {}), **(labels or {})},
        },
        "type": item.get("type", "Opaque"),
        "data": {k: base64.b64encode(v).decode() for k, v in sorted(data.items())},
    }
    result = subprocess.run(
        [kubeseal(), "--cert", str(cert), "--scope", "strict", "--format", "yaml"],
        input=json.dumps(secret).encode(), capture_output=True)
    secret.clear()
    if result.returncode != 0:
        die(f"kubeseal failed for {item['name']}: {result.stderr.decode().strip()[:300]}")
    target = env_dir(env) / "sealed" / f"{item['namespace']}.{item['name']}.yaml"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(result.stdout)
    return target


def write_kustomization(env: str) -> None:
    namespaces = load_catalogue()["environments"][env]
    d = env_dir(env)
    sealed = sorted(p.relative_to(d).as_posix() for p in (d / "sealed").glob("*.yaml")) if (d / "sealed").exists() else []
    k: dict = {"apiVersion": "kustomize.config.k8s.io/v1beta1", "kind": "Kustomization", "resources": sealed}
    if (d / "jwks.json").exists():
        k["configMapGenerator"] = [{
            "name": "identity-jwks", "namespace": namespaces["app"], "files": ["jwks.json"],
            # A fixed name: the gateway mounts it by name, and an in-place update reaches the
            # mounted file without restarting the gateway.
            "options": {"disableNameSuffixHash": True, "labels": {"app.kubernetes.io/part-of": "ems"}},
        }]
    d.mkdir(parents=True, exist_ok=True)
    (d / "kustomization.yaml").write_text(GENERATED + yaml.safe_dump(k, sort_keys=False))


def cmd_template(args) -> None:
    catalogue = load_catalogue()
    print(f"# Value files for `seal.py seal {args.env} NAME --from DIR` (one file per key; names only).")
    for e in entries(catalogue, args.env):
        if e["source"] == "provisioned":
            continue
        need = "required" if e["is_required"] else "optional"
        for key in e["keys"]:
            print(f"DIR/{e['name']}/{key}\t# {need}, {e['source']}: {e.get('supplier', e.get('created_by', ''))}")
        for key in e.get("optional_keys", []):
            print(f"DIR/{e['name']}/{key}\t# optional key")


def cmd_fetch_cert(args) -> None:
    require_context(args.context)
    pem = subprocess.run([kubeseal(), "--context", args.context, "--fetch-cert",
                          "--controller-namespace", CONTROLLER_NS, "--controller-name", CONTROLLER],
                         capture_output=True)
    if pem.returncode != 0 or b"BEGIN CERTIFICATE" not in pem.stdout:
        die(f"could not fetch the sealing certificate from {args.context}: {pem.stderr.decode().strip()[:300]}")
    cert_path(args.env).parent.mkdir(parents=True, exist_ok=True)
    cert_path(args.env).write_bytes(pem.stdout)
    write_kustomization(args.env)
    print(f"{args.env}: {cert_summary(pem.stdout)}")


def cmd_seal(args) -> None:
    catalogue = load_catalogue()
    source = outside_repo(Path(args.from_dir))
    for name in args.names:
        item = entry(catalogue, args.env, name)
        folder = source / name
        if not folder.is_dir():
            die(f"{folder} does not exist (see `seal.py template {args.env}`)", 2)
        allowed = set(item["keys"]) | set(item.get("optional_keys", []))
        present = {p.name for p in folder.iterdir() if p.is_file()}
        if present - allowed:
            die(f"{name}: unexpected files {sorted(present - allowed)}; expected keys {sorted(allowed)}", 2)
        missing = [k for k in item["keys"] if k not in present or (folder / k).stat().st_size == 0]
        if missing:
            die(f"{name}: missing or empty value files {missing}", 2)
        data = {k: (folder / k).read_bytes() for k in sorted(present)}
        target = seal_secret(args.env, item, data)
        print(f"sealed {item['namespace']}/{name} keys={sorted(data)} -> {target.relative_to(REPO)}")
    write_kustomization(args.env)


def cmd_capture(args) -> None:
    catalogue = load_catalogue()
    require_context(args.context)
    check_cluster_cert(args.env, args.context)
    for name in args.names:
        item = entry(catalogue, args.env, name)
        live = json.loads(kubectl("get", "secret", name, "-n", item["namespace"], "-o", "json", context=args.context))
        data = {k: base64.b64decode(v) for k, v in (live.get("data") or {}).items()}
        missing = [k for k in item["keys"] if not data.get(k)]
        if missing:
            die(f"{item['namespace']}/{name} in {args.context} lacks keys {missing}; not sealing it", 2)
        labels = {k: v for k, v in (live["metadata"].get("labels") or {}).items()}
        item = {**item, "type": live.get("type", item.get("type", "Opaque"))}
        target = seal_secret(args.env, item, data, labels)
        data.clear()
        print(f"captured {item['namespace']}/{name} keys={sorted(k for k in item['keys'])} -> {target.relative_to(REPO)}")
    write_kustomization(args.env)


def check_cluster_cert(env: str, context: str) -> None:
    """Refuse to seal for env if the cluster behind context has a different sealing key."""
    if not cert_path(env).exists():
        die(f"no sealing certificate for {env}: run `seal.py fetch-cert {env} --context {context}`", 2)
    pem = subprocess.run([kubeseal(), "--context", context, "--fetch-cert", "--controller-namespace", CONTROLLER_NS,
                          "--controller-name", CONTROLLER], capture_output=True).stdout
    if pem.strip() != cert_path(env).read_bytes().strip():
        die(f"the sealing certificate of {context} differs from deploy/secrets/{env}/sealing-cert.pem; "
            "a new controller key? see docs/secrets.md#sealing-keys", 1)


# --- signing keys ----------------------------------------------------------------------------

def b64url_uint(hex_digits: str) -> str:
    raw = bytes.fromhex(hex_digits if len(hex_digits) % 2 == 0 else "0" + hex_digits).lstrip(b"\0")
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def public_jwk(public_pem: bytes) -> dict:
    """RS256 JWK with the RFC 7638 thumbprint as kid, as identity-service computes it."""
    text = subprocess.run(["openssl", "pkey", "-pubin", "-noout", "-text"], input=public_pem,
                          capture_output=True, check=True).stdout.decode()
    modulus = re.search(r"Modulus:\s*((?:[0-9a-f]{2}:?\s*)+)", text).group(1)
    exponent = int(re.search(r"Exponent:\s*(\d+)", text).group(1))
    n = b64url_uint(re.sub(r"[^0-9a-f]", "", modulus))
    e = b64url_uint(format(exponent, "x"))
    thumbprint = json.dumps({"e": e, "kty": "RSA", "n": n}, separators=(",", ":"), sort_keys=True)
    kid = base64.urlsafe_b64encode(hashlib.sha256(thumbprint.encode()).digest()).rstrip(b"=").decode()
    return {"kty": "RSA", "use": "sig", "alg": "RS256", "kid": kid, "n": n, "e": e}


def jwks_path(env: str) -> Path:
    return env_dir(env) / "jwks.json"


def read_jwks(env: str) -> dict:
    return json.loads(jwks_path(env).read_text()) if jwks_path(env).exists() else {"keys": []}


def write_jwks(env: str, jwks: dict) -> None:
    jwks_path(env).parent.mkdir(parents=True, exist_ok=True)
    jwks_path(env).write_text(json.dumps(jwks, indent=2) + "\n")
    write_kustomization(env)


def cmd_jwt_keygen(args) -> None:
    out = outside_repo(Path(args.out)) / "identity-jwt"
    if out.exists() and any(out.iterdir()):
        die(f"{out} already holds a keypair; move it away first (the old key may still be needed)", 2)
    out.mkdir(parents=True, exist_ok=True, mode=0o700)
    private, public = out / "jwt-private.pem", out / "jwt-public.pem"
    old = os.umask(0o077)
    try:
        subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:3072",
                        "-out", str(private)], check=True, capture_output=True)
        subprocess.run(["openssl", "pkey", "-in", str(private), "-pubout", "-out", str(public)],
                       check=True, capture_output=True)
    finally:
        os.umask(old)
    jwk = public_jwk(public.read_bytes())
    jwks = read_jwks(args.env)
    jwks["keys"] = [k for k in jwks["keys"] if k["kid"] != jwk["kid"]] + [jwk]
    write_jwks(args.env, jwks)
    print(f"new signing key kid={jwk['kid']} in {out}; published in deploy/secrets/{args.env}/jwks.json "
          f"({len(jwks['keys'])} key(s)). Next: apply the key set, then `seal {args.env} identity-jwt --from {out.parent}`.")


def cmd_jwks(args) -> None:
    jwks = read_jwks(args.env)
    if args.action == "list":
        for k in jwks["keys"]:
            print(k["kid"])
        return
    remaining = [k for k in jwks["keys"] if k["kid"] != args.kid]
    if len(remaining) == len(jwks["keys"]):
        die(f"kid {args.kid} is not in deploy/secrets/{args.env}/jwks.json", 2)
    if not remaining:
        die("refusing to remove the last published key: the gateway would reject every token", 2)
    write_jwks(args.env, {"keys": remaining})
    print(f"retired kid={args.kid}; {len(remaining)} key(s) remain published")


def main() -> None:
    envs = list(load_catalogue()["environments"])
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("template"); p.add_argument("env", choices=envs); p.set_defaults(func=cmd_template)
    p = sub.add_parser("fetch-cert"); p.add_argument("env", choices=envs); p.add_argument("--context", required=True)
    p.set_defaults(func=cmd_fetch_cert)
    p = sub.add_parser("seal"); p.add_argument("env", choices=envs); p.add_argument("names", nargs="+")
    p.add_argument("--from", dest="from_dir", required=True); p.set_defaults(func=cmd_seal)
    p = sub.add_parser("capture"); p.add_argument("env", choices=envs); p.add_argument("names", nargs="+")
    p.add_argument("--context", required=True); p.set_defaults(func=cmd_capture)
    p = sub.add_parser("jwt-keygen"); p.add_argument("env", choices=envs); p.add_argument("--out", required=True)
    p.set_defaults(func=cmd_jwt_keygen)
    p = sub.add_parser("jwks"); p.add_argument("env", choices=envs); p.add_argument("action", choices=["list", "retire"])
    p.add_argument("kid", nargs="?"); p.set_defaults(func=cmd_jwks)
    args = parser.parse_args()
    if getattr(args, "action", None) == "retire" and not args.kid:
        parser.error("retire needs a KID")
    args.func(args)


if __name__ == "__main__":
    main()
