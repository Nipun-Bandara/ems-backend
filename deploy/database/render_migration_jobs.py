#!/usr/bin/env python3
"""Render the pre-rollout Flyway migration Jobs for one EMS release (docs/postgres.md#migrations).

    render_migration_jobs.py RENDERED_OVERLAY_YAML LIVE_DEPLOYMENTS_JSON [--all] [service ...]
        > jobs.yaml

Reads the release exactly as `kubectl kustomize deploy/k8s/overlays/<env>` renders it and the
Deployments currently live in its namespace. For every domain service whose image differs from
the live one (or the services named, or all with --all) it emits one Job that runs that
release's own image with Flyway enabled, against that service's database only, as that
service's migrator role, and then exits. Job names carry a hash of the image, so a release
migrates each database at most once; Flyway's PostgreSQL advisory lock serialises any
concurrent run against the same database.

The Job does not reference the release's ConfigMaps (they do not exist in the cluster until
the rollout is applied): the database settings are resolved from the render and inlined.
Writes the names of the emitted Jobs, one per line, to stderr.
"""
import hashlib
import json
import os
import re
import sys

import yaml

CALLBACKS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "flyway-callbacks")
PLACEHOLDER = re.compile(r"\$\{([A-Za-z0-9_.]+)(?::([^}]*))?\}")
IMAGE_JAVA_OPTIONS = "-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp"
# Migrate-only start: Flyway runs during context refresh, nothing else is created eagerly (no
# web server, listeners, schedulers, broker, cache or storage clients), and the JVM exits as
# soon as the refresh completes; a failed migration fails the refresh and exits non-zero.
MIGRATE_ONLY = "-Dspring.context.exit=onRefresh"


def fail(msg):
    print(f"render_migration_jobs: {msg}", file=sys.stderr)
    sys.exit(2)


def resolve(value, variables, what):
    def sub(m):
        if m.group(1) in variables:
            return variables[m.group(1)]
        if m.group(2) is not None:
            return m.group(2)
        fail(f"{what}: ${{{m.group(1)}}} is not defined by the release's ConfigMaps")
    return PLACEHOLDER.sub(sub, value)


def main(argv):
    args = [a for a in argv if not a.startswith("--")]
    if len(args) < 2:
        fail(__doc__.strip().splitlines()[2].strip())
    rendered_path, live_path, wanted = args[0], args[1], set(args[2:])
    migrate_all = "--all" in argv

    docs = [d for d in yaml.safe_load_all(open(rendered_path)) if d]
    live = {d["metadata"]["name"]: d["spec"]["template"]["spec"]["containers"][0]["image"]
            for d in json.load(open(live_path)).get("items", [])}
    configmaps = {d["metadata"]["name"]: d.get("data") or {} for d in docs if d["kind"] == "ConfigMap"}
    namespaces = [d["metadata"]["name"] for d in docs if d["kind"] == "Namespace"]
    if len(namespaces) != 1:
        fail("the render must contain exactly one Namespace")
    namespace = namespaces[0]

    services = {}
    for d in docs:
        if d["kind"] != "Deployment":
            continue
        labels = d["spec"]["template"]["metadata"].get("labels", {})
        container = d["spec"]["template"]["spec"]["containers"][0]
        if labels.get("app.kubernetes.io/component") != "domain-service":
            continue
        if not any(e["name"] == "DB_URL" for e in container.get("env", [])):
            continue
        services[d["metadata"]["name"]] = d
    unknown = wanted - set(services)
    if unknown:
        fail(f"not a database-backed service in this release: {', '.join(sorted(unknown))}")

    callbacks = {f: open(os.path.join(CALLBACKS, f)).read() for f in sorted(os.listdir(CALLBACKS))}
    out = [{
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {"name": "ems-flyway-callbacks", "namespace": namespace,
                     "labels": {"app.kubernetes.io/part-of": "ems",
                                "app.kubernetes.io/component": "database-migration"}},
        "data": callbacks,
    }]
    names = []
    for name, d in sorted(services.items()):
        pod = d["spec"]["template"]["spec"]
        container = pod["containers"][0]
        image = container["image"]
        if wanted and name not in wanted:
            continue
        if not wanted and not migrate_all and live.get(name) == image:
            continue

        variables = {}
        for src in container.get("envFrom", []):
            ref = src.get("configMapRef", {}).get("name")
            if ref in configmaps:
                variables.update(configmaps[ref])
        env = {e["name"]: e for e in container.get("env", [])}
        db_url = resolve(env["DB_URL"]["value"], variables, f"{name} DB_URL")
        db_secret = env["DB_USERNAME"]["valueFrom"]["secretKeyRef"]["name"]
        java_options = variables.get("JAVA_TOOL_OPTIONS") or IMAGE_JAVA_OPTIONS
        app_role = name.removesuffix("-service").replace("-", "_") + "_app"
        job = f"{name}-migrate-{hashlib.sha256(image.encode()).hexdigest()[:10]}"
        labels = {
            "app.kubernetes.io/name": f"{name}-migration",
            "app.kubernetes.io/instance": name,
            "app.kubernetes.io/component": "database-migration",
            "app.kubernetes.io/part-of": "ems",
        }
        environment = d["metadata"].get("labels", {}).get("ems.io/environment")
        if environment:
            labels["ems.io/environment"] = environment

        job_env = [
            {"name": "DB_URL", "value": db_url},
            {"name": "DB_USERNAME", "valueFrom": {"secretKeyRef": {"name": f"{db_secret}-migrator", "key": "username"}}},
            {"name": "DB_PASSWORD", "valueFrom": {"secretKeyRef": {"name": f"{db_secret}-migrator", "key": "password"}}},
            {"name": "SPRING_FLYWAY_ENABLED", "value": "true"},
            {"name": "SPRING_FLYWAY_LOCATIONS", "value": "classpath:db/migration,filesystem:/etc/ems/flyway-callbacks"},
            {"name": "SPRING_APPLICATION_JSON", "value": json.dumps(
                {"spring": {"flyway": {"placeholders": {"ems_app_role": app_role}}}})},
            {"name": "SPRING_MAIN_LAZY_INITIALIZATION", "value": "true"},
            {"name": "SPRING_MAIN_WEB_APPLICATION_TYPE", "value": "none"},
            {"name": "JAVA_TOOL_OPTIONS", "value": f"{java_options} {MIGRATE_ONLY}"},
        ]
        for key in ("EMS_ENVIRONMENT", "SPRING_PROFILES_ACTIVE"):
            if key in variables:
                job_env.append({"name": key, "value": variables[key]})

        mounts = [{"name": "tmp", "mountPath": "/tmp"},
                  {"name": "flyway-callbacks", "mountPath": "/etc/ems/flyway-callbacks", "readOnly": True}]
        volumes = [{"name": "tmp", "emptyDir": {"sizeLimit": "64Mi"}},
                   {"name": "flyway-callbacks", "configMap": {"name": "ems-flyway-callbacks"}}]
        # The PostgreSQL CA (sslmode=verify-full), mounted exactly as the service mounts it.
        for v in pod.get("volumes", []):
            if v["name"] == "postgres-ca":
                volumes.append(v)
                mounts += [m for m in container.get("volumeMounts", []) if m["name"] == "postgres-ca"]

        out.append({
            "apiVersion": "batch/v1",
            "kind": "Job",
            "metadata": {"name": job, "namespace": namespace, "labels": labels,
                         "annotations": {"ems.io/image": image, "ems.io/database-url": db_url}},
            "spec": {
                # One attempt: a failed migration needs a person and a new release, not a retry.
                "backoffLimit": 0,
                "parallelism": 1,
                "completions": 1,
                "activeDeadlineSeconds": 900,
                "ttlSecondsAfterFinished": 604800,
                "template": {
                    "metadata": {"labels": labels},
                    "spec": {
                        "restartPolicy": "Never",
                        "automountServiceAccountToken": False,
                        "enableServiceLinks": False,
                        "securityContext": pod.get("securityContext", {}),
                        "containers": [{
                            "name": "migrate",
                            "image": image,
                            "imagePullPolicy": container.get("imagePullPolicy", "IfNotPresent"),
                            "env": job_env,
                            "securityContext": container.get("securityContext", {}),
                            "resources": {"requests": {"cpu": "100m", "memory": "384Mi"},
                                          "limits": {"cpu": "1", "memory": "768Mi"}},
                            "volumeMounts": mounts,
                        }],
                        "volumes": volumes,
                    },
                },
            },
        })
        names.append(job)

    yaml.safe_dump_all(out, sys.stdout, sort_keys=False)
    for n in names:
        print(n, file=sys.stderr)


if __name__ == "__main__":
    main(sys.argv[1:])
