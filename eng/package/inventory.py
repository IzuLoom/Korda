"""Inspect the actual one-product artifacts, identities, notices and compiled trust."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/api"))
from support import compile_tests, java_tool, run, sdk
sys.path.insert(0, str(ROOT / "eng/native"))
from elf import MACHINES
from macho import arm64_dylib
from pe import amd64_dll
from runtimes import MACOS, RUNTIME_SETS, WINDOWS, host_runtime_set


def sha(data):
    return hashlib.sha256(data).hexdigest()


def inspect(jar, pom, classpath, runtime_set="linux"):
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    model = ET.parse(pom).getroot()
    def value(name):
        return model.findtext("m:" + name, namespaces=ns)
    version = value("version")
    if (value("groupId"), value("artifactId")) != ("io.github.izuloom.korda", "mxc") or model.find("m:parent", ns) is not None:
        raise AssertionError("Candidate must have the parent-free sole product coordinate")
    production = {}
    for dependency in model.findall("m:dependencies/m:dependency", ns):
        fields = {child.tag.split("}")[-1]: child.text for child in dependency}
        scope = fields.get("scope", "compile")
        if scope == "system": raise AssertionError("System-scoped dependencies cannot be hidden from release inventory")
        if scope != "test":
            if scope not in {"compile", "provided", "runtime"}: raise AssertionError("Unexpected dependency scope")
            production[(fields["groupId"], fields["artifactId"])] = fields.get("version")
    if production != {("tools.jackson.core", "jackson-core"): "3.3.0", ("org.jspecify", "jspecify"): "1.0.0"}:
        raise AssertionError("Undeclared product dependency or changed reviewed third-party cohort")

    classes = ROOT / "target/package-check/trust"
    cp = compile_tests([ROOT / "eng/package/TrustInventory.java"], classpath, classes)
    output = run([java_tool("java"), "-cp", cp, "TrustInventory"], capture=True)
    compiled = dict(line.split("=", 1) for line in output.splitlines())
    if compiled["SDK_VERSION"] != version:
        raise AssertionError("Compiled SDK version differs from effective parent-free product POM")
    sizes = {}
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or any(name.startswith("/") or ".." in name.split("/") for name in names):
            raise AssertionError("Duplicate or unsafe ZIP entries")
        manifest = archive.read("META-INF/MANIFEST.MF").decode()
        if any(line.lower().startswith("main-class:") for line in manifest.splitlines()):
            raise AssertionError("SDK JAR must not contain an application Main-Class")
        if any("HelloWorld" in name or name.endswith((".rs", ".c", ".o", ".log", ".py")) for name in names):
            raise AssertionError("Old bootstrap or raw producer material leaked into main JAR")
        audit = json.loads(archive.read("META-INF/korda-mxc/expected-runtimes.json"))
        runtimes = set(audit["runtimes"])
        trust_fields = {"SDK_VERSION", "NATIVE_VERSION", "UPSTREAM_COMMIT", "ABI_SHA256", "SCHEMA_SHA256"}
        if (audit["sdkVersion"] != version or runtimes != set(RUNTIME_SETS[runtime_set])
                or set(compiled) != runtimes | trust_fields):
            raise AssertionError("Wrong one-JAR runtime audit inventory")
        for runtime in sorted(runtimes):
            prefix = "META-INF/korda-mxc/" + runtime + "/"
            raw = archive.read(prefix + "runtime.json")
            if sha(raw) != compiled[runtime] or sha(raw) != audit["runtimes"][runtime]["manifestSha256"]:
                raise AssertionError("Original manifest bytes differ from compiled trust")
            identity = json.loads(raw)
            for name, expected in (("sdkVersion", version), ("nativeVersion", compiled["NATIVE_VERSION"]),
                                   ("upstreamCommit", compiled["UPSTREAM_COMMIT"]), ("abiManifestSha256", compiled["ABI_SHA256"]),
                                   ("runtimeId", runtime)):
                if identity[name] != expected: raise AssertionError("Manifest cohort mismatch: " + name)
            expected_paths = {prefix + "runtime.json"}
            for file in identity["files"]:
                name = prefix + file["path"]
                expected_paths.add(name)
                content = archive.read(name)
                if sha(content) != file["sha256"]: raise AssertionError("JAR entry changed after native trust generation: " + name)
                if file["role"] == "shared-library":
                    if runtime == MACOS:
                        if not arm64_dylib(content):
                            raise AssertionError("Wrong embedded Mach-O architecture")
                    elif runtime == WINDOWS:
                        if not amd64_dll(content):
                            raise AssertionError("Wrong embedded PE architecture or image type")
                    elif content[:6] != b"\x7fELF\x02\x01" or int.from_bytes(content[18:20], "little") != MACHINES[runtime]:
                        raise AssertionError("Wrong embedded ELF architecture")
                if file["role"] in {"shared-library", "notice"} and file["executable"]:
                    raise AssertionError("Non-helper runtime file has executable permission")
            actual_paths = {name for name in names if name.startswith(prefix) and not name.endswith("/")}
            if actual_paths != expected_paths: raise AssertionError("Undeclared or absent runtime resource")
            sizes[runtime] = {"uncompressed": sum(archive.getinfo(path).file_size for path in actual_paths),
                              "compressed": sum(archive.getinfo(path).compress_size for path in actual_paths),
                              "manifestSha256": sha(raw)}
        namespaces = {name.split("/")[2] for name in names if name.startswith("META-INF/korda-mxc/") and not name.endswith("/")}
        if namespaces != {"expected-runtimes.json", *runtimes}:
            raise AssertionError("Unsupported runtime family or generated probe in the product")
        for item in json.loads((ROOT / "eng/package/license-inventory.json").read_text()):
            if sha(archive.read(item["resource"])) != item["sha256"]:
                raise AssertionError("Missing or altered dependency notice: " + item["resource"])
        if archive.read("META-INF/LICENSE") != (ROOT / "LICENSE").read_bytes() or not archive.read("META-INF/NOTICE"):
            raise AssertionError("SDK license/notice missing")
    for suffix in ("sources", "javadoc"):
        attachment = jar.with_name(jar.stem + "-" + suffix + ".jar")
        if not attachment.is_file(): raise FileNotFoundError("Missing standard product attachment: " + attachment.name)
        with zipfile.ZipFile(attachment) as archive:
            names = archive.namelist()
            if any(name.startswith(("META-INF/korda-mxc/", "META-INF/native-image/")) or name.endswith((".so", ".dll", ".dylib")) for name in names):
                raise AssertionError("Native assets or AOT metadata leaked into " + suffix)
            if suffix == "sources" and not any(name.endswith("RuntimeExpectations.java") for name in names):
                raise AssertionError("Sources attachment lost required generated Java input")
        sizes[suffix] = {"bytes": attachment.stat().st_size, "sha256": sha(attachment.read_bytes())}
    result = {"sdkVersion": version, "jarSha256": sha(jar.read_bytes()), "jarBytes": jar.stat().st_size,
              "artifacts": sizes, "compiledTrust": compiled, "thirdPartyNotices": 7}
    directory = ROOT / "target/package-check"
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "inventory.json").write_text(json.dumps(result, sort_keys=True, indent=2) + "\n")
    print(json.dumps(result, sort_keys=True))
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--pom", type=Path, required=True)
    parser.add_argument("--runtime-set", choices=RUNTIME_SETS, default=host_runtime_set())
    arguments = parser.parse_args()
    os.environ["MXC_CANDIDATE_JAR"] = str(arguments.jar.resolve(strict=True))
    candidate, classpath = sdk()
    inspect(candidate, arguments.pom.resolve(strict=True), classpath, arguments.runtime_set)
