#!/usr/bin/env python3
"""Render and check the RabbitMQ platform overlays (docs/rabbitmq.md).

    deploy/platform/rabbitmq/validate.py [overlay ...]

Without arguments it checks cluster/overlays/{development,staging,production} against the
matching application overlay (deploy/k8s/overlays/<environment>). Requires kubectl (or
kustomize) on PATH and PyYAML.
"""
import os
import re
import shutil
import subprocess
import sys

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
OVERLAYS = os.path.join(HERE, "cluster", "overlays")
APP_OVERLAYS = os.path.join(HERE, "..", "..", "k8s", "overlays")
SERVICES = ["identity", "employee", "org", "leave", "timesheet", "claim", "recruitment",
            "engagement", "document", "notification"]
# Queue names each service declares through QueueFactory (<prefix>.q/.retry/.parked).
QUEUE_PREFIXES = {s: [s] for s in SERVICES}
QUEUE_PREFIXES["notification"] = ["notification"] + [f"notification.{c}" for c in
                                                     ("leave", "timesheet", "claim", "recruitment", "engagement", "inbox")]
REPLICAS = {"development": 1, "staging": 3, "production": 3}
PRIVATE_PORTS = {5672, 15671, 15672, 25672, 4369}


def render(path):
    tool = ["kubectl", "kustomize"] if shutil.which("kubectl") else ["kustomize", "build"]
    out = subprocess.run(tool + [path], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip())
    return [d for d in yaml.safe_load_all(out.stdout) if d]


def all_queues():
    return {f"{p}.{k}" for prefixes in QUEUE_PREFIXES.values() for p in prefixes for k in ("q", "retry", "parked")}


def check(path):
    env = os.path.basename(os.path.normpath(path))
    failures = []
    fail = failures.append
    docs = render(path)
    by = {}
    for d in docs:
        by.setdefault(d["kind"], []).append(d)

    namespaces = by.get("Namespace", [])
    if len(namespaces) != 1:
        return [f"expected one Namespace, found {len(namespaces)}"]
    ns = namespaces[0]["metadata"]["name"]
    if ns != f"ems-{env}-rabbitmq":
        fail(f"namespace is {ns}, expected ems-{env}-rabbitmq")
    if namespaces[0]["metadata"].get("labels", {}).get("pod-security.kubernetes.io/enforce") != "restricted":
        fail(f"namespace {ns} does not enforce the restricted Pod Security Standard")
    for d in docs:
        if d["kind"] != "Namespace" and d["metadata"].get("namespace") != ns:
            fail(f"{d['kind']}/{d['metadata']['name']} is not in namespace {ns}")
    if by.get("Secret"):
        fail("Secrets must not be rendered: credentials come from tools/provision.sh")

    # Cluster: replicas, persistence, TLS, pinned image, private service.
    clusters = by.get("RabbitmqCluster", [])
    if len(clusters) != 1:
        return failures + [f"expected one RabbitmqCluster, found {len(clusters)}"]
    spec = clusters[0]["spec"]
    if spec.get("replicas") != REPLICAS.get(env):
        fail(f"replicas {spec.get('replicas')}, expected {REPLICAS.get(env)}")
    if not re.search(r"@sha256:[0-9a-f]{64}$", spec.get("image", "")):
        fail("broker image is not pinned by digest")
    if "emptyDir" in spec.get("persistence", {}) or not spec.get("persistence", {}).get("storage"):
        fail("broker storage must be a persistent volume")
    if spec.get("service", {}).get("type", "ClusterIP") != "ClusterIP":
        fail("broker Service must be ClusterIP")
    if not spec.get("tls", {}).get("secretName"):
        fail("broker TLS is not configured")
    limits, requests = spec["resources"].get("limits", {}), spec["resources"].get("requests", {})
    if limits.get("memory") != requests.get("memory"):
        fail("broker memory request must equal its limit")
    config = spec.get("rabbitmq", {}).get("additionalConfig", "")
    if "cluster_partition_handling = pause_minority" not in config:
        fail("partition handling is not pause_minority")
    if REPLICAS.get(env, 1) > 1:
        anti = spec.get("affinity", {}).get("podAntiAffinity", {})
        if not anti:
            fail("multi-node cluster has no pod anti-affinity")
        if env == "production" and not anti.get("requiredDuringSchedulingIgnoredDuringExecution"):
            fail("production nodes must be required to run on separate hosts")
    pdbs = by.get("PodDisruptionBudget", [])
    if len(pdbs) != 1 or pdbs[0]["spec"].get("maxUnavailable") != 1:
        fail("expected one PodDisruptionBudget with maxUnavailable 1")

    # Certificate names cover the host the application overlay connects to.
    endpoints = {}
    app_path = os.path.join(APP_OVERLAYS, env, "environment.env")
    for line in open(app_path):
        if "=" in line and not line.startswith("#"):
            k, v = line.strip().split("=", 1)
            endpoints[k] = v
    host = endpoints.get("RABBITMQ_HOST", "")
    certs = {c["metadata"]["name"]: c for c in by.get("Certificate", [])}
    server = certs.get("ems-rabbitmq-server")
    if not server or host not in server["spec"].get("dnsNames", []):
        fail(f"server certificate does not name {host} (application RABBITMQ_HOST)")
    if host != f"ems-rabbitmq.{ns}.svc":
        fail(f"application RABBITMQ_HOST {host} is not this environment's broker")
    if endpoints.get("RABBITMQ_PORT") != "5671" or endpoints.get("SPRING_RABBITMQ_SSL_ENABLED") != "true":
        fail("application overlay does not use AMQPS on 5671")

    # Topology: one vhost matching the application overlay, retained, quorum by default.
    vhosts = by.get("Vhost", [])
    if len(vhosts) != 1:
        return failures + [f"expected one Vhost, found {len(vhosts)}"]
    vhost = vhosts[0]["spec"]
    if vhost["name"] != f"ems-{env}" or vhost["name"] != endpoints.get("SPRING_RABBITMQ_VIRTUAL_HOST"):
        fail(f"vhost {vhost['name']} does not match ems-{env} / the application overlay")
    if vhost.get("defaultQueueType") != "quorum" or vhost.get("deletionPolicy") != "retain":
        fail("vhost must default to quorum queues and be retained on deletion")
    for kind in ("Queue", "Exchange", "Binding"):
        if by.get(kind):
            fail(f"{kind} resources are owned by the applications (QueueFactory), not the operator")

    users = {u["metadata"]["name"]: u for u in by.get("User", [])}
    perms = {p["spec"]["userReference"]["name"]: p for p in by.get("Permission", [])}
    queues = all_queues()
    for svc in SERVICES + ["replay"]:
        name = f"ems-{svc}"
        user = users.get(name)
        if not user or user["spec"].get("importCredentialsSecret", {}).get("name") != f"ems-rabbitmq-user-{svc}":
            fail(f"User {name} missing or not importing ems-rabbitmq-user-{svc}")
            continue
        if user["spec"].get("tags"):
            fail(f"User {name} has management tags {user['spec']['tags']}")
        perm = perms.get(name)
        if not perm or perm["spec"].get("vhost") != vhost["name"]:
            fail(f"Permission for {name} missing or not on vhost {vhost['name']}")
            continue
        p = perm["spec"]["permissions"]
        if svc == "replay":
            if p["configure"] != "^$" or not re.fullmatch(p["write"], "ems.events") or re.fullmatch(p["write"], "ems.dlx"):
                fail("replay login may only publish to ems.events and declare nothing")
            if any(re.fullmatch(p["read"], q) for q in queues if not q.endswith(".parked")):
                fail("replay login can read a queue that is not parked")
            continue
        own = {f"{prefix}.{k}" for prefix in QUEUE_PREFIXES[svc] for k in ("q", "retry", "parked")}
        for right in ("configure", "write", "read"):
            pattern = re.compile(p[right])
            for q in own | {"ems.events", "ems.dlx"}:
                if not pattern.fullmatch(q):
                    fail(f"{name} lacks {right} on {q}")
            for q in queues - own:
                if pattern.fullmatch(q):
                    fail(f"{name} has {right} on another service's queue {q}")
            if pattern.fullmatch("amq.default") or pattern.fullmatch("other.exchange"):
                fail(f"{name} {right} pattern is wider than its own resources")
    extra = set(users) - {f"ems-{s}" for s in SERVICES + ["replay"]}
    if extra:
        fail(f"unexpected Users {sorted(extra)}")
    for pol in by.get("Policy", []):
        if pol["spec"].get("vhost") != vhost["name"]:
            fail(f"Policy {pol['metadata']['name']} is not on vhost {vhost['name']}")

    # Network: default deny; management and plain AMQP never reachable from applications.
    policies = {p["metadata"]["name"]: p for p in by.get("NetworkPolicy", [])}
    deny = policies.get("default-deny")
    if not deny or deny["spec"].get("podSelector") != {} or set(deny["spec"].get("policyTypes", [])) != {"Ingress", "Egress"}:
        fail("missing default-deny NetworkPolicy")
    apps = policies.get("rabbitmq-from-applications")
    if apps:
        sources = apps["spec"]["ingress"][0]["from"]
        if sources[0]["namespaceSelector"]["matchLabels"].get("kubernetes.io/metadata.name") != f"ems-{env}":
            fail("broker admits an application namespace other than this environment's")
        ports = {p["port"] for p in apps["spec"]["ingress"][0]["ports"]}
        if ports != {5671}:
            fail(f"applications may reach ports {sorted(ports)}; only 5671 is allowed")
    else:
        fail("missing rabbitmq-from-applications NetworkPolicy")
    for name, pol in policies.items():
        if name in ("rabbitmq-cluster-internal", "default-deny", "dns", "broker-tools-egress"):
            continue
        for rule in pol["spec"].get("ingress", []):
            ports = {p["port"] for p in rule.get("ports", [])}
            from_operator = all(s.get("namespaceSelector", {}).get("matchLabels", {}).get("kubernetes.io/metadata.name")
                                == "rabbitmq-system" for s in rule.get("from", []))
            if not rule.get("ports"):
                fail(f"{name} admits every port")
            elif ports & PRIVATE_PORTS and not from_operator:
                fail(f"{name} exposes private ports {sorted(ports & PRIVATE_PORTS)} outside the operators")
    return failures


def main(argv):
    targets = argv or [os.path.join(OVERLAYS, e) for e in ("development", "staging", "production")]
    status = 0
    for path in targets:
        try:
            problems = check(path)
        except RuntimeError as e:
            problems = [f"render failed: {e}"]
        name = os.path.basename(os.path.normpath(path))
        if problems:
            status = 1
            for p in problems:
                print(f"FAIL  {name}: {p}")
        else:
            print(f"OK    {name} (structure)")
    return status


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
