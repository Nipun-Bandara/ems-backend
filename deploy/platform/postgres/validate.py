#!/usr/bin/env python3
"""Render and check the PostgreSQL platform overlays (docs/postgres.md).

    deploy/platform/postgres/validate.py [--deployable] [overlay ...]

Without arguments it checks cluster/overlays/{development,staging,production}. Requires kubectl
(or kustomize) on PATH and PyYAML. Structural checks always run; --deployable also refuses
placeholder endpoints and documentation-range CIDRs, as deploy/k8s/overlays/validate.py does
for the application overlays.
"""
import ipaddress
import os
import re
import shutil
import subprocess
import sys

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
OVERLAYS = os.path.join(HERE, "cluster", "overlays")
SERVICES = ["identity", "employee", "org", "leave", "timesheet", "claim", "recruitment",
            "engagement", "document", "notification"]
EXPECTED = {  # environment: (instances, database suffix, synchronous replication required)
    "development": (1, "_dev", False),
    "staging": (2, "_staging", False),
    "production": (3, "_prod", True),
}
PLACEHOLDER = re.compile(r"(\.invalid\b|example\.(com|org|net)\b|ENVIRONMENT|APPLICATION_NAMESPACE)")
DOC_NETS = [ipaddress.ip_network(n) for n in ("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24")]
PRIVILEGED = ("superuser", "createdb", "createrole", "replication", "bypassrls")


def render(path):
    tool = ["kubectl", "kustomize"] if shutil.which("kubectl") else ["kustomize", "build"]
    out = subprocess.run(tool + [path], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip())
    return [d for d in yaml.safe_load_all(out.stdout) if d], out.stdout


def check(path, deployable):
    env = os.path.basename(os.path.normpath(path))
    failures = []
    fail = failures.append
    docs, text = render(path)
    by = {}
    for d in docs:
        by.setdefault(d["kind"], []).append(d)

    namespaces = by.get("Namespace", [])
    if len(namespaces) != 1:
        return [f"expected one Namespace, found {len(namespaces)}"]
    ns = namespaces[0]["metadata"]["name"]
    if namespaces[0]["metadata"].get("labels", {}).get("pod-security.kubernetes.io/enforce") != "restricted":
        fail(f"namespace {ns} does not enforce the restricted Pod Security Standard")
    for d in docs:
        if d["kind"] != "Namespace" and d["metadata"].get("namespace") != ns:
            fail(f"{d['kind']}/{d['metadata']['name']} is not in namespace {ns}")
    for d in by.get("Secret", []):
        fail(f"Secret/{d['metadata']['name']} is rendered from the repository")

    clusters = by.get("Cluster", [])
    if len(clusters) != 1:
        return failures + [f"expected one Cluster, found {len(clusters)}"]
    spec = clusters[0]["spec"]
    instances, suffix, sync = EXPECTED.get(env, (None, None, None))
    if instances is not None and spec.get("instances") != instances:
        fail(f"instances={spec.get('instances')}, expected {instances} for {env}")
    if spec.get("enableSuperuserAccess", False):
        fail("superuser access is enabled")
    if "@sha256:" not in spec.get("imageName", ""):
        fail("PostgreSQL image is not pinned by digest")
    if sync and spec.get("postgresql", {}).get("synchronous", {}).get("dataDurability") != "required":
        fail("production must require synchronous replication")
    if (spec.get("instances") or 1) > 1 and not spec.get("affinity", {}).get("enablePodAntiAffinity"):
        fail("replicated cluster without pod anti-affinity")
    if not any(p.get("isWALArchiver") for p in spec.get("plugins", [])):
        fail("no WAL archiver configured")
    if not spec.get("certificates", {}).get("serverTLSSecret"):
        fail("no server certificate from the environment CA")

    roles = {r["name"]: r for r in spec.get("managed", {}).get("roles", [])}
    hba = spec.get("postgresql", {}).get("pg_hba", [])
    if not hba or not re.fullmatch(r"host\s+all\s+\+ems_services\s+all\s+reject", hba[-1]):
        fail("pg_hba does not end by rejecting ems_services")
    databases = {d["metadata"]["name"]: d["spec"] for d in by.get("Database", [])}
    for svc in SERVICES:
        for kind in ("app", "migrator"):
            role = roles.get(f"{svc}_{kind}")
            if not role:
                fail(f"role {svc}_{kind} is missing")
                continue
            for attr in PRIVILEGED:
                if role.get(attr):
                    fail(f"role {svc}_{kind} has {attr}")
            if "ems_services" not in role.get("inRoles", []):
                fail(f"role {svc}_{kind} is not in ems_services (pg_hba would not confine it)")
            if role.get("passwordSecret", {}).get("name") != f"ems-{svc}-{kind}":
                fail(f"role {svc}_{kind} does not read its password from Secret ems-{svc}-{kind}")
        if not any(re.match(rf"hostssl\s+/\^{svc}_db\S*\s+{svc}_app,{svc}_migrator\s", h) for h in hba):
            fail(f"pg_hba has no TLS rule for {svc}")
        db = databases.get(f"{svc}-db")
        if not db:
            fail(f"Database {svc}-db is missing")
            continue
        if suffix is not None and db.get("name") != f"{svc}_db{suffix}":
            fail(f"Database {svc}-db is named {db.get('name')}, expected {svc}_db{suffix}")
        if db.get("owner") != f"{svc}_migrator":
            fail(f"database {db.get('name')} is owned by {db.get('owner')}")
        if db.get("databaseReclaimPolicy", "retain") != "retain":
            fail(f"database {db.get('name')} would be dropped with its resource")
        if {"name": "public", "type": "revoke"} not in db.get("permissions", {}).get("all", []):
            fail(f"database {db.get('name')} keeps PUBLIC privileges")
        if [c["name"] for c in db.get("permissions", {}).get("connect", [])] != [f"{svc}_app"]:
            fail(f"database {db.get('name')} grants CONNECT to other than {svc}_app")

    if not by.get("ScheduledBackup"):
        fail("no ScheduledBackup")
    stores = by.get("ObjectStore", [])
    if len(stores) != 1 or not stores[0]["spec"].get("retentionPolicy"):
        fail("expected one ObjectStore with a retention policy")
    elif not stores[0]["spec"]["configuration"]["destinationPath"].endswith(f"/{env}"):
        fail("backup destinationPath is not environment-specific")

    policies = {p["metadata"]["name"]: p for p in by.get("NetworkPolicy", [])}
    deny = policies.get("default-deny", {}).get("spec", {})
    if deny.get("podSelector") != {} or sorted(deny.get("policyTypes", [])) != ["Egress", "Ingress"]:
        fail("no default-deny NetworkPolicy")
    clients = policies.get("postgres-from-applications", {}).get("spec", {}).get("ingress", [{}])[0].get("from", [])
    if [c.get("namespaceSelector", {}).get("matchLabels", {}).get("kubernetes.io/metadata.name") for c in clients] != [f"ems-{env}"]:
        fail(f"PostgreSQL clients are not limited to namespace ems-{env}")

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
    paths = [a for a in argv if not a.startswith("--")] or [os.path.join(OVERLAYS, e) for e in EXPECTED]
    bad = 0
    for path in paths:
        try:
            failures = check(path, deployable)
        except RuntimeError as e:
            failures = [f"render failed: {e}"]
        mode = "deployable" if deployable else "structure"
        print(f"{'FAIL' if failures else 'OK'}    {os.path.relpath(path)} ({mode})")
        for f in failures:
            print(f"      - {f}")
        bad += bool(failures)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
