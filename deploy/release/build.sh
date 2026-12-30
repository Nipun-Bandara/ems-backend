#!/usr/bin/env bash
# Build, test, scan and publish backend images for one development commit (docs/cd.md).
#
#     deploy/release/build.sh --sha SHA --out DIR IMAGE...
#
# 1. Tests: `mvn verify` of the images' modules and what they depend on (ems-common included).
# 2. Images: one `docker build` per image, labelled with its source revision.
# 3. Scan: Trivy, every image; HIGH or CRITICAL vulnerabilities that have a fixed version fail,
#    unless deploy/release/trivy-baseline.yaml accepts that finding and has not expired.
# 4. Publish, only if every image passed: push REGISTRY/<image>:sha-<SHA>, read its digest back
#    from the registry (DIR/built/<image>.json), then move the `development` tag to it.
# A failure at any step pushes nothing. Evidence goes to DIR/evidence/{tests,scans}.json, and to
# the job summary when GITHUB_STEP_SUMMARY is set.
#
# Environment: EMS_REGISTRY (default: images.yaml), TRIVY_IMAGE, TRIVY_CACHE_DIR,
# TRIVY_SEVERITY (default HIGH,CRITICAL), SKIP_TESTS=true (local harness only: package without
# tests; the evidence says so).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
TRIVY_IMAGE="${TRIVY_IMAGE:-aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36}"
TRIVY_CACHE_DIR="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}"
TRIVY_SEVERITY="${TRIVY_SEVERITY:-HIGH,CRITICAL}"
SHA="" OUT="" IMAGES=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --sha) SHA=$2; shift 2 ;;
    --out) OUT=$2; shift 2 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) IMAGES+=("$1"); shift ;;
  esac
done
[[ "$SHA" =~ ^[0-9a-f]{40}$ && -n "$OUT" && ${#IMAGES[@]} -gt 0 ]] || { sed -n '4p' "$0" >&2; exit 2; }
[[ "$(git -C "$REPO" rev-parse HEAD)" == "$SHA" ]] || { echo "build: the checkout is not at $SHA" >&2; exit 2; }
REGISTRY="${EMS_REGISTRY:-$(python3 -c 'import sys,yaml; print(yaml.safe_load(open(sys.argv[1]))["registry"])' "$HERE/images.yaml")}"
SOURCE_URL="https://github.com/$(python3 -c 'import sys,yaml; print(yaml.safe_load(open(sys.argv[1]))["repositories"]["backend"])' "$HERE/images.yaml")"
mkdir -p "$OUT/evidence" "$OUT/built" "$OUT/scans" "$TRIVY_CACHE_DIR"
OUT=$(cd "$OUT" && pwd)
summary() { [[ -n "${GITHUB_STEP_SUMMARY:-}" ]] && echo "$*" >>"$GITHUB_STEP_SUMMARY"; return 0; }
module() { python3 -c 'import sys,yaml; print(yaml.safe_load(open(sys.argv[1]))["images"][sys.argv[2]]["module"])' "$HERE/images.yaml" "$1"; }

MODULES=$(for i in "${IMAGES[@]}"; do module "$i"; done | paste -sd,)

# --- 1. Tests ---------------------------------------------------------------------------------
echo "== tests: $MODULES (and the modules they depend on)"
if [[ "${SKIP_TESTS:-false}" == true ]]; then
  (cd "$REPO" && mvn -B -q package -DskipTests -pl "$MODULES" -am)
  echo '{"result": "skipped", "note": "SKIP_TESTS=true (local harness)", "modules": "'"$MODULES"'"}' >"$OUT/evidence/tests.json"
else
  rc=0
  (cd "$REPO" && mvn -B verify -pl "$MODULES" -am) >"$OUT/maven.log" 2>&1 || rc=$?
  python3 - "$REPO" "$MODULES" "$rc" "$OUT/evidence/tests.json" <<'EOF'
import glob, json, sys, xml.etree.ElementTree as ET
repo, modules, rc, out = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4]
totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
failed = []
for f in glob.glob(f"{repo}/*/target/*-reports/TEST-*.xml"):
    suite = ET.parse(f).getroot()
    for k in totals:
        totals[k] += int(suite.get(k, 0))
    for case in suite.iter("testcase"):
        if case.find("failure") is not None or case.find("error") is not None:
            failed.append(f"{case.get('classname')}.{case.get('name')}")
json.dump({"result": "passed" if rc == 0 else "failed", "command": f"mvn verify -pl {modules} -am",
           **totals, "failed": failed[:50]}, open(out, "w"), indent=2)
print(f"tests: {totals['tests']} run, {totals['failures']} failures, {totals['errors']} errors, {totals['skipped']} skipped")
for name in failed[:20]:
    print(f"  FAILED {name}")
EOF
  if [[ $rc -ne 0 ]]; then
    grep -E "^\[ERROR\]" "$OUT/maven.log" | head -40 >&2
    summary "### Tests failed"$'\n\n'"\`mvn verify -pl $MODULES -am\`; nothing was published. Failing tests are listed in the log."
    echo "build: tests failed; nothing was published" >&2
    exit 1
  fi
fi

# --- 2. Images --------------------------------------------------------------------------------
for img in "${IMAGES[@]}"; do
  echo "== image $img"
  docker build -q --label "org.opencontainers.image.revision=$SHA" --label "org.opencontainers.image.source=$SOURCE_URL" \
    --label "io.ems.image=$img" -t "$REGISTRY/$img:sha-$SHA" "$REPO/$(module "$img")" >/dev/null
done

# --- 3. Scan ----------------------------------------------------------------------------------
scan_failed=()
# The scan baseline (release.py baseline): findings accepted until a date; new ones still fail.
BASELINE_ARGS=()
if [[ -f "$HERE/trivy-baseline.yaml" ]]; then
  BASELINE_ARGS=(-v "$HERE/trivy-baseline.yaml:/baseline.yaml:ro")
  IGNORE=(--ignorefile /baseline.yaml)
else
  IGNORE=()
fi
for img in "${IMAGES[@]}"; do
  echo "== scan $img ($TRIVY_SEVERITY, fixable only)"
  rc=0
  docker run --rm -u "$(id -u):$(stat -c %g /var/run/docker.sock)" -v /var/run/docker.sock:/var/run/docker.sock:ro -v "$TRIVY_CACHE_DIR:/cache" \
    -v "$OUT/scans:/out" "${BASELINE_ARGS[@]}" "$TRIVY_IMAGE" image "${IGNORE[@]}" --cache-dir /cache --quiet --scanners vuln --severity "$TRIVY_SEVERITY" --ignore-unfixed \
    --exit-code 1 --format json --output "/out/$img.json" "$REGISTRY/$img:sha-$SHA" || rc=$?
  [[ $rc -eq 0 ]] || scan_failed+=("$img")
  [[ -s "$OUT/scans/$img.json" ]] || { echo "build: trivy produced no report for $img (exit $rc)" >&2; exit 1; }
done
python3 - "$OUT/scans" "$OUT/evidence/scans.json" "$TRIVY_SEVERITY" "${GITHUB_STEP_SUMMARY:-}" <<'EOF'
import json, pathlib, sys
scans, out, severity, summary = pathlib.Path(sys.argv[1]), sys.argv[2], sys.argv[3], sys.argv[4]
result, lines = {}, []
for f in sorted(scans.glob("*.json")):
    report = json.loads(f.read_text())
    vulns = [(r.get("Target"), v) for r in report.get("Results") or [] for v in r.get("Vulnerabilities") or []]
    counts = {}
    for _, v in vulns:
        counts[v["Severity"]] = counts.get(v["Severity"], 0) + 1
    result[f.stem] = {"result": "failed" if vulns else "passed", "policy": f"{severity}, fixable", "counts": counts,
                      "findings": [{"id": v["VulnerabilityID"], "severity": v["Severity"], "package": v["PkgName"],
                                    "installed": v.get("InstalledVersion"), "fixed": v.get("FixedVersion"), "target": t}
                                   for t, v in vulns[:50]]}
    print(f"scan {f.stem}: {'FAILED ' + str(counts) if vulns else 'passed'}")
    for t, v in vulns[:15]:
        line = f"  {v['Severity']:8} {v['VulnerabilityID']:20} {v['PkgName']} {v.get('InstalledVersion')} -> fixed in {v.get('FixedVersion')} ({t})"
        print(line); lines.append(line)
json.dump(result, open(out, "w"), indent=2)
if summary and lines:
    open(summary, "a").write("### Image scan findings\n\n```\n" + "\n".join(lines) + "\n```\n")
EOF
if [[ ${#scan_failed[@]} -gt 0 ]]; then
  echo "build: image scan failed for ${scan_failed[*]}: upgrade the packages listed above; nothing was published" >&2
  exit 1
fi

# --- 4. Publish -------------------------------------------------------------------------------
for img in "${IMAGES[@]}"; do
  docker push -q "$REGISTRY/$img:sha-$SHA" >/dev/null
  ref=$(python3 "$HERE/release.py" record "$img" "$REGISTRY/$img:sha-$SHA" --sha "$SHA" --out-dir "$OUT/built")
  docker tag "$REGISTRY/$img:sha-$SHA" "$REGISTRY/$img:development"
  docker push -q "$REGISTRY/$img:development" >/dev/null
  echo "published $ref"
  summary "- \`$img\` → \`$ref\`"
done
