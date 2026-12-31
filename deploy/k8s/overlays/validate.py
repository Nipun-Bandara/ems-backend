#!/usr/bin/env python3
"""Render and check EMS environment overlays (docs/deployment.md).

    deploy/k8s/overlays/validate.py [--deployable] [overlay ...]

Without arguments it checks development, staging and production. Requires kubectl (or
kustomize) on PATH and PyYAML.

Structural checks always run and must pass for every committed overlay. --deployable adds the
gate CD runs before applying: no placeholder host, endpoint or CIDR, and every image pinned by
digest. A committed overlay whose values are still placeholders therefore renders, but is never
accepted as deployable by accident.
"""
import ipaddress
import os
import re
import shutil
import subprocess
import sys

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OVERLAYS = ["development", "staging", "production"]
NAMESPACED_EXEMPT = {"Namespace"}
CREDENTIAL_NAME = re.compile(r"(PASSWORD|SECRET|TOKEN|API_KEY|PRIVATE_KEY|ACCESS_KEY)$", re.I)
PLACEHOLDER = re.compile(r"(\.invalid\b|example\.(com|org|net)\b|CHANGE_?ME|REPLACE_?ME)", re.I)
DOC_NETS = [ipaddress.ip_network(n) for n in ("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24")]
DIGEST = re.compile(r"@sha256:[0-9a-f]{64}$")


def render(overlay):
    tool = ["kubectl", "kustomize"] if shutil.which("kubectl") else ["kustomize", "build"]
    out = subprocess.run(tool + [overlay], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip())
    return [d for d in yaml.safe_load_all(out.stdout) if d], out.stdout


def containers(doc):
    spec = doc.get("spec", {}).get("template", {}).get("spec", {})
    return spec.get("containers", []) + spec.get("initContainers", [])


def check(overlay, deployable):
    name = os.path.basename(os.path.normpath(overlay))
    failures = []
    fail = failures.append
    docs, text = render(overlay)
    kinds = {}
    for d in docs:
        kinds.setdefault(d["kind"], []).append(d)

    namespaces = kinds.get("Namespace", [])
    if len(namespaces) != 1:
        fail(f"expected exactly one Namespace, found {len(namespaces)}")
        return failures
    ns = namespaces[0]["metadata"]["name"]
    labels = namespaces[0]["metadata"].get("labels", {})
    if labels.get("pod-security.kubernetes.io/enforce") != "restricted":
        fail(f"namespace {ns} does not enforce the restricted Pod Security Standard")
    for d in docs:
        if d["kind"] not in NAMESPACED_EXEMPT and d["metadata"].get("namespace") != ns:
            fail(f"{d['kind']}/{d['metadata']['name']} is not in namespace {ns}")

    # Secrets are provisioned by the platform, never rendered from the repository.
    for d in kinds.get("Secret", []):
        fail(f"Secret/{d['metadata']['name']} is rendered from the repository")
    for d in kinds.get("ConfigMap", []):
        for k, v in (d.get("data") or {}).items():
            if CREDENTIAL_NAME.search(k):
                fail(f"ConfigMap/{d['metadata']['name']} carries credential-like key {k}")
    for d in kinds.get("Deployment", []):
        for c in containers(d):
            for e in c.get("env", []):
                if CREDENTIAL_NAME.search(e["name"]) and "value" in e:
                    fail(f"Deployment/{d['metadata']['name']} sets {e['name']} as a literal")

    for d in kinds.get("ResourceQuota", []) or [None]:
        if d is None:
            fail("no ResourceQuota")
    if not kinds.get("LimitRange"):
        fail("no LimitRange")

    pdb_selectors = [p["spec"]["selector"]["matchLabels"] for p in kinds.get("PodDisruptionBudget", [])]
    for d in kinds.get("Deployment", []):
        dn = d["metadata"]["name"]
        sel = d["spec"]["selector"]["matchLabels"]
        pod = d["spec"]["template"]["spec"]
        if not pod.get("securityContext", {}).get("runAsNonRoot"):
            fail(f"Deployment/{dn} does not require a non-root user")
        for c in containers(d):
            # Init containers run to completion; Kubernetes allows them no such probes.
            for probe in ("startupProbe", "livenessProbe", "readinessProbe"):
                if probe not in c and c in d["spec"]["template"]["spec"]["containers"]:
                    fail(f"Deployment/{dn} has no {probe}")
            res = c.get("resources", {})
            if not res.get("requests") or not res.get("limits", {}).get("memory"):
                fail(f"Deployment/{dn} lacks resource requests or a memory limit")
            image = c["image"]
            if image.endswith(":latest") or (":" not in image.rsplit("/", 1)[-1] and "@" not in image):
                fail(f"Deployment/{dn} image {image} has no explicit tag or digest")
            if deployable and not DIGEST.search(image):
                fail(f"Deployment/{dn} image {image} is not pinned by digest")
        replicas = d["spec"].get("replicas", 1)
        has_pdb = sel in pdb_selectors
        if replicas >= 2 and not has_pdb:
            fail(f"Deployment/{dn} runs {replicas} replicas without a PodDisruptionBudget")
        if replicas < 2 and has_pdb:
            fail(f"Deployment/{dn} has a PodDisruptionBudget but a single replica (blocks node drains)")

    policies = {p["metadata"]["name"]: p for p in kinds.get("NetworkPolicy", [])}
    for required in ("default-deny-ingress", "default-deny-egress", "egress-dns", "domain-services-from-gateway"):
        if required not in policies:
            fail(f"NetworkPolicy/{required} missing")
    gw_from = policies.get("api-gateway-ingress", {}).get("spec", {}).get("ingress", [])
    if any("from" not in rule for rule in gw_from):
        fail("api-gateway accepts ingress from any source")
    for fe in ("ems-frontend", "ems-frontend-assets"):
        fe_from = policies.get(f"{fe}-ingress", {}).get("spec", {}).get("ingress", [])
        if any("from" not in rule for rule in fe_from):
            fail(f"{fe} accepts ingress from any source, not only the ingress controller")

    # Only the frontend (and its static files) is published; browser API calls go through its BFF.
    for r in kinds.get("HTTPRoute", []):
        for rule in r["spec"].get("rules", []):
            for b in rule.get("backendRefs", []):
                if b["name"] not in ("ems-frontend", "ems-frontend-assets"):
                    fail(f"HTTPRoute/{r['metadata']['name']} publishes {b['name']}")
    gateways = kinds.get("Gateway", [])
    for g in gateways:
        for listener in g["spec"]["listeners"]:
            if listener["protocol"] == "HTTPS" and not listener.get("tls", {}).get("certificateRefs"):
                fail(f"Gateway/{g['metadata']['name']} HTTPS listener has no certificate")
    if not any(l["protocol"] == "HTTPS" for g in gateways for l in g["spec"]["listeners"]):
        fail("no HTTPS listener")

    endpoints = next((c["data"] for c in kinds.get("ConfigMap", []) if c["metadata"]["name"].startswith("ems-endpoints")), {})
    runtime = next((c["data"] for c in kinds.get("ConfigMap", []) if c["metadata"]["name"].startswith("ems-runtime")), {})
    host = endpoints.get("PUBLIC_HOST", "")
    for key in ("ALLOWED_ORIGINS", "STORAGE_ALLOWED_ORIGINS", "FRONTEND_URL"):
        if endpoints.get(key) != f"https://{host}":
            fail(f"{key}={endpoints.get(key)} is not https://{host}")
    if not runtime.get("EMS_DB_SUFFIX"):
        fail("EMS_DB_SUFFIX is empty: databases would not be environment-specific")
    if not endpoints.get("SPRING_RABBITMQ_VIRTUAL_HOST"):
        fail("no environment-specific RabbitMQ virtual host")
    if endpoints.get("POSTGRES_SSLMODE") not in ("require", "verify-ca", "verify-full"):
        fail(f"POSTGRES_SSLMODE={endpoints.get('POSTGRES_SSLMODE')} does not require TLS")

    if deployable:
        for m in sorted(set(m.group(0) for m in PLACEHOLDER.finditer(text))):
            fail(f"placeholder value remains: {m}")
        for p in policies.values():
            for rule in p["spec"].get("egress", []):
                for to in rule.get("to", []):
                    cidr = to.get("ipBlock", {}).get("cidr")
                    if cidr and any(ipaddress.ip_network(cidr).subnet_of(n) for n in DOC_NETS):
                        fail(f"NetworkPolicy/{p['metadata']['name']} still targets placeholder {cidr}")

    return failures


def main(argv):
    deployable = "--deployable" in argv
    overlays = [a for a in argv if not a.startswith("--")] or [os.path.join(HERE, o) for o in DEFAULT_OVERLAYS]
    bad = 0
    for overlay in overlays:
        label = os.path.relpath(overlay)
        try:
            failures = check(overlay, deployable)
        except RuntimeError as e:
            failures = [f"render failed: {e}"]
        mode = "deployable" if deployable else "structure"
        if failures:
            bad += 1
            print(f"FAIL  {label} ({mode})")
            for f in failures:
                print(f"      - {f}")
        else:
            print(f"OK    {label} ({mode})")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
