#!/usr/bin/env python3
"""Release preflight: every Secret and private dependency an environment still lacks (docs/secrets.md).

    preflight.py repo                         CI: catalogue matches what the overlays reference,
                                              and no plaintext Secret is committed
    preflight.py ENV                          what the repository still lacks for ENV
    preflight.py ENV --context CTX            ... and what the cluster behind CTX lacks

Prints one line per check (OK / MISSING / FAIL) and exits 1 if anything is missing, so a release
can be gated on it. It never prints a secret value: in a cluster it reads key names and value
lengths only, and for identity-jwt the public key.
"""

from __future__ import annotations

import argparse
import base64
import ipaddress
import json
import re
import subprocess
import sys
from pathlib import Path

import yaml

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
sys.path.insert(0, str(HERE))
import seal as tool  # noqa: E402  (deploy/secrets/seal.py)

OVERLAYS = REPO / "deploy/k8s/overlays"
# Endpoints a release needs, from each overlay's environment.env: Kubernetes cards do not create
# these dependencies, so each must name a provisioned or externally supplied service.
ENDPOINT_KEYS = ["PUBLIC_HOST", "POSTGRES_HOST", "RABBITMQ_HOST", "REDIS_HOST", "STORAGE_ENDPOINT",
                 "STORAGE_PUBLIC_ENDPOINT", "MAIL_HOST", "MAIL_FROM"]
EGRESS = {"egress-redis": "Redis", "egress-storage": "object storage", "egress-smtp": "SMTP"}
# Where plaintext Secrets must never be committed.
PLAINTEXT_SCAN = ["deploy/secrets", "deploy/k8s/overlays/development", "deploy/k8s/overlays/staging",
                  "deploy/k8s/overlays/production", "deploy/k8s/overlays/components", "deploy/k8s/base",
                  "deploy/platform/postgres/cluster", "deploy/platform/rabbitmq/cluster",
                  "deploy/platform/sealed-secrets/controller"]

results: list[tuple[str, str, str]] = []


def report(status: str, what: str, detail: str = "") -> None:
    results.append((status, what, detail))


def render(path: Path) -> list[dict]:
    out = subprocess.run(["kubectl", "kustomize", str(path)], capture_output=True, text=True)
    if out.returncode != 0:
        report("FAIL", f"render {path.relative_to(REPO)}", out.stderr.strip()[:200])
        return []
    return [d for d in yaml.safe_load_all(out.stdout) if d]


def referenced_secrets(docs: list[dict]) -> set[str]:
    names = set()
    for d in docs:
        spec = d.get("spec", {}) or {}
        if d["kind"] in ("Deployment", "StatefulSet", "Job"):
            pod = spec["template"]["spec"]
            for c in pod.get("containers", []) + pod.get("initContainers", []):
                for e in c.get("env", []) or []:
                    ref = (e.get("valueFrom") or {}).get("secretKeyRef")
                    if ref:
                        names.add(ref["name"])
                for e in c.get("envFrom", []) or []:
                    if "secretRef" in e:
                        names.add(e["secretRef"]["name"])
            for v in pod.get("volumes", []) or []:
                if "secret" in v:
                    names.add(v["secret"]["secretName"])
                for s in (v.get("projected") or {}).get("sources", []) or []:
                    if "secret" in s:
                        names.add(s["secret"]["name"])
        if d["kind"] == "Gateway":
            for listener in spec.get("listeners", []):
                for ref in ((listener.get("tls") or {}).get("certificateRefs") or []):
                    names.add(ref["name"])
    return names


def check_catalogue_matches_overlays(catalogue: dict) -> None:
    for env in catalogue["environments"]:
        docs = render(OVERLAYS / env)
        if not docs:
            continue
        known = {e["name"] for e in tool.entries(catalogue, env) if e["ns_kind"] == "app"}
        unknown = sorted(referenced_secrets(docs) - known)
        if unknown:
            report("FAIL", f"{env}: overlay references Secrets missing from catalogue.yaml", ", ".join(unknown))
        else:
            report("OK", f"{env}: every Secret the overlay references is in the catalogue")


def check_no_plaintext() -> None:
    found = []
    for base in PLAINTEXT_SCAN:
        for path in sorted((REPO / base).rglob("*.y*ml")):
            if ".work" in path.parts:
                continue
            try:
                docs = list(yaml.safe_load_all(path.read_text()))
            except yaml.YAMLError:
                continue
            for d in docs:
                if isinstance(d, dict) and d.get("kind") == "Secret" and (d.get("data") or d.get("stringData")):
                    found.append(str(path.relative_to(REPO)))
                if isinstance(d, dict) and d.get("kind") == "Kustomization":
                    for gen in d.get("secretGenerator", []) or []:
                        if gen.get("literals"):
                            found.append(f"{path.relative_to(REPO)} (secretGenerator literals)")
    if found:
        report("FAIL", "plaintext Secret committed", ", ".join(sorted(set(found))))
    else:
        report("OK", "no plaintext Secret in deploy/ manifests (only SealedSecrets and references)")


def check_sealed_files(env: str) -> None:
    """Every committed SealedSecret is strict-scoped and names a catalogue Secret."""
    names = {(e["namespace"], e["name"]) for e in tool.entries(tool.load_catalogue(), env)}
    for path in sorted((tool.env_dir(env) / "sealed").glob("*.yaml")) if (tool.env_dir(env) / "sealed").exists() else []:
        d = yaml.safe_load(path.read_text())
        meta = d.get("metadata", {})
        annotations = meta.get("annotations") or {}
        loose = any(annotations.get(f"sealedsecrets.bitnami.com/{a}") == "true" for a in ("namespace-wide", "cluster-wide"))
        if d.get("kind") != "SealedSecret" or loose or (meta.get("namespace"), meta.get("name")) not in names:
            report("FAIL", f"{env}: {path.name}", "not a strict-scope SealedSecret for a catalogue entry")


def endpoints(env: str) -> dict[str, str]:
    values = {}
    for line in (OVERLAYS / env / "environment.env").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip()
    return values


def check_endpoints(env: str) -> None:
    values = endpoints(env)
    for key in ENDPOINT_KEYS:
        v = values.get(key, "")
        if not v or ".invalid" in v or "example." in v:
            report("MISSING", f"{env}: endpoint {key}", f"{v or 'unset'} is a placeholder; record the provisioned or supplied endpoint")
        else:
            report("OK", f"{env}: endpoint {key}", v)
    docs = render(OVERLAYS / env)
    documentation = [ipaddress.ip_network(n) for n in ("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24")]
    for d in docs:
        if d["kind"] == "NetworkPolicy" and d["metadata"]["name"] in EGRESS:
            peers = [p for rule in d["spec"].get("egress", []) for p in rule.get("to", [])]
            placeholder = [p["ipBlock"]["cidr"] for p in peers if "ipBlock" in p and
                           any(ipaddress.ip_network(p["ipBlock"]["cidr"]).subnet_of(n) for n in documentation)]
            label = EGRESS[d["metadata"]["name"]]
            if placeholder:
                report("MISSING", f"{env}: egress to {label}", f"{', '.join(placeholder)} is an RFC 5737 placeholder")
            else:
                report("OK", f"{env}: egress to {label}")


def check_repo_env(env: str, catalogue: dict) -> None:
    cert = tool.cert_path(env)
    if cert.exists():
        end = subprocess.run(["openssl", "x509", "-noout", "-checkend", str(30 * 86400)], input=cert.read_bytes(), capture_output=True)
        report("OK" if end.returncode == 0 else "MISSING", f"{env}: sealing certificate",
               tool.cert_summary(cert.read_bytes()) + ("" if end.returncode == 0 else " (expires within 30 days)"))
    else:
        report("MISSING", f"{env}: sealing certificate", f"run `seal.py fetch-cert {env} --context <cluster>`")
    jwks = tool.read_jwks(env)
    report("OK" if jwks["keys"] else "MISSING", f"{env}: published signing key set (identity-jwks)",
           f"{len(jwks['keys'])} key(s)" if jwks["keys"] else f"run `seal.py jwt-keygen {env} --out <dir outside the repo>`")
    check_sealed_files(env)
    sealed = {p.name for p in (tool.env_dir(env) / "sealed").glob("*.yaml")} if (tool.env_dir(env) / "sealed").exists() else set()
    in_cluster: dict[str, int] = {}
    for e in tool.entries(catalogue, env):
        if not e["is_required"]:
            continue
        committed = f"{e['namespace']}.{e['name']}.yaml" in sealed
        if committed:
            report("OK", f"{env}: {e['namespace']}/{e['name']}", "sealed in repository")
        elif e["source"] == "provisioned":
            in_cluster[e["created_by"]] = in_cluster.get(e["created_by"], 0) + 1
        else:
            report("MISSING", f"{env}: {e['namespace']}/{e['name']}", f"{e['source']}: {e.get('supplier', e.get('created_by'))}; seal it with seal.py")
    for script, count in in_cluster.items():
        report("INFO", f"{env}: {count} Secrets created in-cluster by {script.split(' ')[0]}", "checked only with --context")


def kubectl_json(context: str, *args: str):
    out = subprocess.run(["kubectl", "--context", context, *args, "-o", "json"], capture_output=True, text=True)
    return json.loads(out.stdout) if out.returncode == 0 else None


def check_cluster(env: str, catalogue: dict, context: str) -> None:
    ctrl = kubectl_json(context, "-n", tool.CONTROLLER_NS, "get", "deploy", tool.CONTROLLER)
    ready = bool(ctrl) and (ctrl.get("status", {}).get("availableReplicas") or 0) >= 1
    report("OK" if ready else "MISSING", f"{env}@{context}: Sealed Secrets controller", "" if ready else "run controller/install.sh")
    if ready and tool.cert_path(env).exists():
        live = subprocess.run([tool.kubeseal(), "--context", context, "--fetch-cert", "--controller-namespace",
                               tool.CONTROLLER_NS, "--controller-name", tool.CONTROLLER], capture_output=True).stdout
        same = live.strip() == tool.cert_path(env).read_bytes().strip()
        report("OK" if same else "FAIL", f"{env}@{context}: cluster sealing key matches sealing-cert.pem",
               "" if same else "this cluster cannot decrypt what was sealed for it; restore the key backup or re-seal")
    for e in tool.entries(catalogue, env):
        if not e["is_required"]:
            continue
        s = kubectl_json(context, "-n", e["namespace"], "get", "secret", e["name"])
        what = f"{env}@{context}: {e['namespace']}/{e['name']}"
        if not s:
            how = e.get("created_by") or f"seal it ({e.get('supplier')})"
            report("MISSING", what, f"absent; {how}")
            continue
        data = s.get("data") or {}
        empty = [k for k in e["keys"] if not data.get(k)]
        report("MISSING" if empty else "OK", what, f"empty or absent keys: {', '.join(empty)}" if empty else "")
    sealed = kubectl_json(context, "get", "sealedsecrets", "-A") or {"items": []}
    namespaces = set(catalogue["environments"][env].values())
    for item in sealed["items"]:
        meta = item["metadata"]
        if meta["namespace"] not in namespaces:
            continue
        synced = next((c for c in item.get("status", {}).get("conditions", []) if c["type"] == "Synced"), None)
        if not synced or synced["status"] != "True":
            report("FAIL", f"{env}@{context}: SealedSecret {meta['namespace']}/{meta['name']} not decrypted",
                   (synced or {}).get("message", "no status yet")[:160])
    app = catalogue["environments"][env]["app"]
    cm = kubectl_json(context, "-n", app, "get", "configmap", "identity-jwks")
    jwt = kubectl_json(context, "-n", app, "get", "secret", "identity-jwt")
    if cm and jwt and (jwt.get("data") or {}).get("jwt-public.pem"):
        kid = tool.public_jwk(base64.b64decode(jwt["data"]["jwt-public.pem"]))["kid"]
        published = [k["kid"] for k in json.loads(cm["data"]["jwks.json"])["keys"]]
        report("OK" if kid in published else "FAIL", f"{env}@{context}: identity's signing key is in the published key set",
               f"kid {kid}" if kid in published else f"kid {kid} not in {published}; the gateway would reject every new token")
    else:
        report("MISSING", f"{env}@{context}: configmap identity-jwks and secret identity-jwt", "apply deploy/secrets/<env>")


def main() -> int:
    catalogue = tool.load_catalogue()
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("target", choices=["repo", *catalogue["environments"]])
    parser.add_argument("--context", help="also check the cluster behind this kubectl context")
    parser.add_argument("--skip-endpoints", action="store_true", help="omit endpoint checks (test harnesses only)")
    args = parser.parse_args()

    check_no_plaintext()
    if args.target == "repo":
        check_catalogue_matches_overlays(catalogue)
        for env in catalogue["environments"]:
            check_sealed_files(env)
    else:
        if not args.skip_endpoints:
            check_endpoints(args.target)
        check_repo_env(args.target, catalogue)
        if args.context:
            check_cluster(args.target, catalogue, args.context)

    width = max(len(w) for _, w, _ in results)
    for status, what, detail in results:
        print(f"{status:8} {what:{width}}  {detail}".rstrip())
    missing = [r for r in results if r[0] in ("MISSING", "FAIL")]
    print(f"\n{len(missing)} missing or failing, {sum(r[0] == 'OK' for r in results)} OK")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
