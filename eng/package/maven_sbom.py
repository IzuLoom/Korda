#!/usr/bin/env python3
"""Generate and validate the fixed one-product CycloneDX 1.6 sidecar."""

from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from eng.build.commands import maven_options, maven_wrapper


def generate(pom=ROOT / "modules/mxc/pom.xml", *, destination=ROOT / "target/release/sbom"):
    model = ET.parse(pom).getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    if any(dependency.findtext("m:scope", namespaces=ns) == "system"
           for dependency in model.findall("m:dependencies/m:dependency", ns)):
        raise AssertionError("A real system dependency cannot be silently excluded from the production SBOM")
    destination.mkdir(parents=True, exist_ok=True)
    dependency_path = destination / "maven-classpath.txt"
    command = [str(maven_wrapper(ROOT)), "-B", "-ntp", *maven_options(),
               "-f", str(pom), "org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom",
               "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
               "-DincludeScope=compile", "-Dmdep.outputFile=" + str(dependency_path),
               "-DschemaVersion=1.6", "-DoutputFormat=json", "-Dcyclonedx.skipAttach=true", "-Dcyclonedx.skipNotDeployed=false",
               "-DincludeBomSerialNumber=false", "-DincludeCompileScope=true", "-DincludeProvidedScope=true",
               "-DincludeRuntimeScope=true", "-DincludeTestScope=false", "-DincludeSystemScope=false",
               "-DoutputDirectory=" + str(destination), "-DoutputName=maven-product.cdx"]
    subprocess.run(command, cwd=ROOT, check=True)
    output = destination / "maven-product.cdx.json"
    value = json.loads(output.read_text())
    if value["specVersion"] != "1.6" or "serialNumber" in value:
        raise AssertionError("Wrong Java SBOM format or non-deterministic serial number")
    subject = value["metadata"]["component"]
    if (subject.get("group"), subject["name"]) != ("io.github.izuloom.korda", "mxc"):
        raise AssertionError("Maven SBOM describes an unpublished aggregate or another product")
    if subject["version"] != model.findtext("m:version", namespaces=ns):
        raise AssertionError("Maven SBOM subject does not match the candidate product version")
    components = {(component.get("group"), component["name"], component["version"]): component
                  for component in value["components"]}
    expected = {("tools.jackson.core", "jackson-core", "3.3.0"), ("org.jspecify", "jspecify", "1.0.0")}
    if set(components) != expected or len(components) != len(value["components"]):
        raise AssertionError("Maven production dependency set differs from the parent-free product")
    for component in components.values():
        if not component.get("hashes") or not component.get("licenses"):
            raise AssertionError("Dependency hash/license identity was lost")
    resolved = [Path(item) for item in dependency_path.read_text().strip().split(os.pathsep)]
    if len(resolved) != len(components):
        raise AssertionError("Resolved production classpath differs from the Maven SBOM")
    for (_, name, version), component in components.items():
        matches = [path for path in resolved if path.name == name + "-" + version + ".jar"]
        if len(matches) != 1:
            raise AssertionError("SBOM component does not identify exactly one resolved dependency JAR")
        digest = hashlib.sha256(matches[0].read_bytes()).hexdigest()
        hashes = [item["content"] for item in component["hashes"] if item["alg"] == "SHA-256"]
        if hashes != [digest]:
            raise AssertionError("SBOM component SHA-256 differs from the resolved dependency JAR")
    references = {component["bom-ref"] for component in components.values()}
    edges = {edge["ref"]: set(edge.get("dependsOn", [])) for edge in value["dependencies"]}
    if (len(edges) != len(value["dependencies"]) or set(edges) != references | {subject["bom-ref"]}
            or edges.get(subject["bom-ref"]) != references or any(edges[ref] for ref in references)
            or any(len(edge.get("dependsOn", [])) != len(set(edge.get("dependsOn", [])))
                   for edge in value["dependencies"])):
        raise AssertionError("Java SBOM production dependency graph differs from resolved modules")
    epoch = int(os.environ.get("SOURCE_DATE_EPOCH") or subprocess.check_output(
        ["git", "show", "-s", "--format=%ct", "HEAD"], cwd=ROOT, text=True))
    value["metadata"]["timestamp"] = datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    sys.path.insert(0, str(ROOT / "eng/native"))
    spec = importlib.util.spec_from_file_location("native_sbom_schema", ROOT / "eng/native/sbom.py")
    native = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(native)
    native.validate_schema(value)
    output.write_text(json.dumps(value, sort_keys=True, indent=2) + "\n")
    return output


if __name__ == "__main__":
    print(generate())
