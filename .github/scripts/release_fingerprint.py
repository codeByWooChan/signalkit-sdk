#!/usr/bin/env python3
"""Fingerprint the published SDK artifacts and compare two builds.

Used by the publish workflow to prove that a build made from a later commit (for example one that
only adds publishing infrastructure) produces the same SDK as the release tag: identical class
files, resources, Android manifests, sources, POM dependencies and Gradle module dependencies.
Javadoc, checksums and signatures are not compared; they did not exist or differ by design.

  release_fingerprint.py fingerprint <maven-repo-root> <version> <out.json>
  release_fingerprint.py compare <baseline.json> <candidate.json>
"""
import hashlib
import io
import json
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

GROUP = "io.github.codebywoochan"
ARTIFACTS = ["signalkit-core", "signalkit-rules", "signalkit-collector", "signalkit-storage", "signalkit", "signalkit-testing"]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def zip_entries(data: bytes, prefix: str = "") -> dict:
    out = {}
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for info in z.infolist():
            if info.is_dir():
                continue
            content = z.read(info.filename)
            if info.filename.endswith(".jar"):
                out.update(zip_entries(content, f"{prefix}{info.filename}!/"))
            else:
                out[prefix + info.filename] = hashlib.sha256(content).hexdigest()
    return out


def pom_summary(path: Path) -> dict:
    root = ET.parse(path).getroot()
    deps = []
    for d in root.findall("m:dependencies/m:dependency", NS):
        get = lambda tag: (d.findtext(f"m:{tag}", default="", namespaces=NS) or "").strip()
        deps.append(":".join([get("groupId"), get("artifactId"), get("version"), get("scope") or "compile", get("optional")]))
    return {"packaging": root.findtext("m:packaging", default="jar", namespaces=NS), "dependencies": sorted(deps)}


def module_summary(path: Path) -> dict:
    data = json.loads(path.read_text())
    variants = {}
    for v in data.get("variants", []):
        if "javadoc" in v["name"].lower():
            continue
        variants[v["name"]] = {
            "attributes": v.get("attributes", {}),
            "dependencies": sorted(f"{d['group']}:{d['module']}:{d.get('version', {}).get('requires', '')}" for d in v.get("dependencies", [])),
            "files": sorted(f["name"] for f in v.get("files", [])),
        }
    return variants


def fingerprint(repo: Path, version: str) -> dict:
    result = {}
    for artifact in ARTIFACTS:
        base = repo / GROUP.replace(".", "/") / artifact / version
        main = next((base / f"{artifact}-{version}.{ext}" for ext in ("aar", "jar") if (base / f"{artifact}-{version}.{ext}").exists()), None)
        if main is None:
            raise SystemExit(f"missing main artifact for {artifact} {version} in {repo}")
        result[artifact] = {
            "main": zip_entries(main.read_bytes()),
            "sources": zip_entries((base / f"{artifact}-{version}-sources.jar").read_bytes()),
            "pom": pom_summary(base / f"{artifact}-{version}.pom"),
            "module": module_summary(base / f"{artifact}-{version}.module"),
        }
    return result


def compare(a: dict, b: dict) -> list:
    problems = []
    for artifact in ARTIFACTS:
        for section in ("main", "sources", "pom", "module"):
            x, y = a[artifact][section], b[artifact][section]
            if x == y:
                continue
            if isinstance(x, dict) and section in ("main", "sources"):
                for key in sorted(set(x) | set(y)):
                    if x.get(key) != y.get(key):
                        state = "added" if key not in x else "removed" if key not in y else "changed"
                        problems.append(f"{artifact} {section}: {state} {key}")
            else:
                problems.append(f"{artifact} {section}: {json.dumps(x, sort_keys=True)} != {json.dumps(y, sort_keys=True)}")
    return problems


def main(argv: list) -> int:
    if len(argv) == 5 and argv[1] == "fingerprint":
        Path(argv[4]).write_text(json.dumps(fingerprint(Path(argv[2]), argv[3]), indent=1, sort_keys=True))
        print(f"fingerprint written for {len(ARTIFACTS)} artifacts")
        return 0
    if len(argv) == 4 and argv[1] == "compare":
        problems = compare(json.loads(Path(argv[2]).read_text()), json.loads(Path(argv[3]).read_text()))
        for p in problems[:200]:
            print(p)
        print("identical SDK content" if not problems else f"{len(problems)} difference(s)")
        return 0 if not problems else 1
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
