#!/usr/bin/env python3
"""Generate compiled runtime trust and copy complete, verified runtime bundles.

Inputs are final native-build outputs, not caller-supplied expected digests.
The generated audit JSON is deliberately not used as a runtime trust authority.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "eng/native"))
from build import verify_runtime
from elf import MACHINES
from macho import arm64_dylib
from pe import amd64_dll
from runtimes import MACOS, WINDOWS, WINDOWS_ONLY_EXPORTS, RUNTIME_SETS, library_name
from source import PINS, canonical_abi, effective_version

UPSTREAM = "c66201839d63cae2239db5e92f1f1d6076cf5181"
ABI_FINGERPRINT = "6894db95891ff6f12013d855ddefadecbc75071828a2e6af99c97a99e7e87862"
SCHEMAS = {
    "0.9.0-alpha": ("stable", "b5839fea7c6fa50aa829c2ebcfb4d8097f4da3693652129a218ccd41d582a7ea"),
    "1.0.0": ("stable", "207254fa94966a800fa70f01a2da73ae813d27fe8847200c92f4dd0e219649c2"),
    "1.1.0-alpha": ("dev", "f897524e847d9798d5d95e1005f8871d3c8460872232da5ee916cfba2a49cffd"),
}
PROBES = {"runtime.glibc", "runtime.openssl", "runtime.elf", "bubblewrap.executable",
          "bubblewrap.userns", "bubblewrap.netns", "bubblewrap.seccomp",
          "bubblewrap.network_helpers", "lxc.executable", "lxc.unprivileged", "lxc.privileged"}
HEX = re.compile(r"[0-9a-f]{64}\Z")
SEGMENT = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\Z")


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def object_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON member: " + key)
        result[key] = value
    return result


def strict_json(data):
    def bad_number(value):
        raise ValueError("Non-JSON number: " + value)
    return json.loads(data.decode("utf-8", errors="strict"),
                      object_pairs_hook=object_pairs, parse_constant=bad_number)


def exact_keys(value, expected):
    if not isinstance(value, dict) or set(value) != set(expected.split()):
        raise ValueError("Unexpected manifest fields; expected " + expected)


def text(value, maximum=256):
    if not isinstance(value, str) or not value or len(value) > maximum or "\0" in value:
        raise ValueError("Invalid manifest string")
    return value


def relative(path):
    text(path, 512)
    if not all(SEGMENT.fullmatch(part) and part not in {".", ".."}
               for part in path.split("/")) or str(PurePosixPath(path)) != path:
        raise ValueError("Unsafe runtime relative path: " + path)
    return path


def digest(value):
    if not isinstance(value, str) or not HEX.fullmatch(value):
        raise ValueError("Invalid SHA-256")
    return value


def abi_identity(path):
    abi, fingerprint = canonical_abi(path)
    if fingerprint != ABI_FINGERPRINT:
        raise ValueError("Complete ABI manifest differs from the reviewed Design values")
    symbols = sorted(row["id"] for row in abi["entries"]
                     if row["kind"] == "function" and row.get("required_in_linux_runtime"))
    if len(symbols) != 48 or abi["upstream"]["commit"] != UPSTREAM:
        raise ValueError("Unexpected reviewed Linux ABI inventory")
    excluded = sorted(row["id"] for row in abi["entries"] if row["kind"] == "function"
                      and row["id"].startswith("mxc_test_"))
    if len(excluded) != 5:
        raise ValueError("Unexpected reviewed test-only symbol inventory")
    return fingerprint, symbols, excluded


def validate_manifest(data, runtime, version, fingerprint):
    if len(data) > 65536:
        raise ValueError("Runtime manifest exceeds 64 KiB")
    value = strict_json(data)
    exact_keys(value, "schemaVersion sdkVersion nativeVersion upstreamCommit runtimeId targetTriple libc abiManifestSha256 nativeFeatures files systemDependencies licenses")
    expected = {"schemaVersion": 1, "sdkVersion": version, "nativeVersion": "1.1.0",
                "upstreamCommit": UPSTREAM, "runtimeId": runtime,
                "targetTriple": PINS["targets"][runtime], "abiManifestSha256": fingerprint,
                "nativeFeatures": []}
    for key, wanted in expected.items():
        if value[key] != wanted or (key == "schemaVersion" and type(value[key]) is not int):
            raise ValueError("Runtime identity mismatch: " + key)
    exact_keys(value["libc"], "family minimumVersion")
    family, pattern = {
        MACOS: ("libSystem", r"[0-9]+\.[0-9]+(?:\.[0-9]+)?"),
        WINDOWS: ("win32", r"[0-9]+\.[0-9]+"),
    }.get(runtime, ("glibc", r"2\.[0-9]+(?:\.[0-9]+)?"))
    if value["libc"]["family"] != family or not re.fullmatch(pattern, value["libc"]["minimumVersion"]):
        raise ValueError("Invalid measured platform minimum for " + runtime)
    if not isinstance(value["files"], list) or not value["files"]:
        raise ValueError("Empty native file inventory")
    paths = {}
    for entry in value["files"]:
        exact_keys(entry, "path role sha256 executable")
        path = relative(entry["path"])
        if path in paths or path == "runtime.json":
            raise ValueError("Duplicate/reserved runtime file path")
        digest(entry["sha256"])
        if entry["role"] not in {"shared-library", "helper", "notice"}:
            raise ValueError("Unknown runtime file role")
        if type(entry["executable"]) is not bool or entry["executable"] != (entry["role"] == "helper"):
            raise ValueError("File executable permission disagrees with its role")
        paths[path] = entry
    libraries = [entry["path"] for entry in paths.values() if entry["role"] == "shared-library"]
    if libraries != ["native/" + library_name(runtime)] or any(e["role"] == "helper" for e in paths.values()):
        raise ValueError("Expected the sole MXC shared library and no optional helper")
    if not isinstance(value["systemDependencies"], list):
        raise ValueError("Invalid dependency inventory")
    seen = set()
    backends, probes = {
        MACOS: ({"runtime"}, {"runtime.dyld"}),
        WINDOWS: ({"runtime"}, {"runtime.pe"}),
    }.get(runtime, ({"runtime", "bubblewrap", "lxc"}, PROBES))
    for entry in value["systemDependencies"]:
        exact_keys(entry, "backend component requirement probe")
        text(entry["component"]); text(entry["requirement"], 1024)
        if entry["backend"] not in backends or entry["probe"] not in probes:
            raise ValueError("Unknown dependency/probe identity")
        identity = tuple(entry[k] for k in sorted(entry))
        if identity in seen:
            raise ValueError("Duplicate dependency descriptor")
        seen.add(identity)
    if not isinstance(value["licenses"], list) or not value["licenses"]:
        raise ValueError("Missing native license inventory")
    seen = set()
    for entry in value["licenses"]:
        exact_keys(entry, "component version licenseExpression noticePath sourceUrl")
        for field in ("component", "version", "licenseExpression"):
            text(entry[field])
        path = relative(entry["noticePath"])
        if paths.get(path, {}).get("role") != "notice":
            raise ValueError("License does not refer to an inventoried notice")
        if not text(entry["sourceUrl"], 2048).startswith("https://"):
            raise ValueError("License source must be an HTTPS URL")
        identity = tuple(entry[k] for k in sorted(entry))
        if identity in seen:
            raise ValueError("Duplicate license descriptor")
        seen.add(identity)
    return value


def verify_tree(directory, manifest):
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError("Native runtime input is not a real directory")
    expected = {"runtime.json"} | {entry["path"] for entry in manifest["files"]}
    actual = set()
    for item in directory.rglob("*"):
        if item.is_symlink() or not (item.is_dir() or item.is_file()):
            raise ValueError("Symlink or special file in native runtime input")
        if item.is_file():
            actual.add(item.relative_to(directory).as_posix())
    if actual != expected:
        raise ValueError("Native runtime file inventory differs from its manifest")
    for entry in manifest["files"]:
        data = (directory / entry["path"]).read_bytes()
        if sha256(data) != entry["sha256"]:
            raise ValueError("Native runtime digest mismatch: " + entry["path"])
        if entry["role"] == "shared-library":
            if manifest["runtimeId"] == MACOS:
                if not arm64_dylib(data):
                    raise ValueError("Wrong Mach-O class, byte order, type or machine")
            elif manifest["runtimeId"] == WINDOWS:
                if not amd64_dll(data):
                    raise ValueError("Wrong PE32+ DLL type or machine")
            elif (data[:6] != b"\x7fELF\x02\x01" or len(data) < 64
                    or int.from_bytes(data[16:18], "little") != 3
                    or int.from_bytes(data[18:20], "little") != MACHINES[manifest["runtimeId"]]):
                raise ValueError("Wrong ELF class, byte order, type or machine")


def schema_identity(upstream):
    rows = []
    for version, (kind, expected) in sorted(SCHEMAS.items()):
        actual = sha256((upstream / f"schemas/{kind}/mxc-config.schema.{version}.json").read_bytes())
        if actual != expected:
            raise ValueError("Schema bytes differ from the reviewed upstream commit: " + version)
        rows.append({"version": version, "sha256": actual})
    return sha256(json.dumps(rows, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode())


def generate(native_root, output_root, abi_path, version, upstream, runtime_set="linux"):
    runtimes = RUNTIME_SETS[runtime_set]
    if not SEGMENT.fullmatch(version):
        raise ValueError("Unsafe effective SDK version")
    fingerprint, symbols, excluded = abi_identity(abi_path)
    schema_hash = schema_identity(upstream)
    bundles = {}
    for runtime in runtimes:
        source = native_root / runtime
        with (source / "runtime.json").open("rb") as stream:
            raw = stream.read(65537)
        manifest = validate_manifest(raw, runtime, version, fingerprint)
        verify_runtime(source, runtime)
        bundles[runtime] = (source, raw, manifest)
    audit = {"schemaVersion": 1, "sdkVersion": version, "nativeVersion": "1.1.0",
             "upstreamCommit": UPSTREAM, "abiManifestSha256": fingerprint,
             "runtimes": {r: {"manifestSha256": sha256(bundles[r][1])} for r in runtimes}}
    sources = output_root / "generated-sources/runtime/io/github/izuloom/korda/mxc/internal/loading"
    resources = output_root / "generated-resources/runtime/META-INF/korda-mxc"
    sources.mkdir(parents=True, exist_ok=True)
    resources.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=".runtime-", dir=resources.parent))
    try:
        for runtime, (source, raw, manifest) in bundles.items():
            shutil.copytree(source, staging / runtime)
            verify_tree(staging / runtime, manifest)
            if (staging / runtime / "runtime.json").read_bytes() != raw:
                raise ValueError("Runtime manifest changed during copying")
        (staging / "expected-runtimes.json").write_text(json.dumps(audit, sort_keys=True, indent=2) + "\n")
        if resources.exists():
            shutil.rmtree(resources)
        staging.replace(resources)
    finally:
        if staging.exists():
            shutil.rmtree(staging)
    quote = lambda value: json.dumps(value, ensure_ascii=True)
    constants = ["package io.github.izuloom.korda.mxc.internal.loading;", "", "import java.util.Map;", "import java.util.List;", "",
                 "/** Generated from verified final native manifests; never edit. */", "final class RuntimeExpectations {",
                 "    private RuntimeExpectations() {}"]
    for field, key in [("SDK_VERSION", "sdkVersion"), ("NATIVE_VERSION", "nativeVersion"),
                       ("UPSTREAM_COMMIT", "upstreamCommit"), ("ABI_SHA256", "abiManifestSha256")]:
        constants.append("    static final String " + field + " = " + quote(audit[key]) + ";")
    constants.append("    static final String SCHEMA_SHA256 = " + quote(schema_hash) + ";")
    constants.append("    static final Map<String, String> MANIFEST_SHA256 = Map.of(")
    constants.append(",\n".join("        " + quote(r) + ", " + quote(audit["runtimes"][r]["manifestSha256"]) for r in runtimes) + ");")
    constants.append("    static final List<String> REQUIRED_SYMBOLS = List.of(\n" + ",\n".join("        " + quote(s) for s in symbols) + ");")
    constants.append("    static final List<String> WINDOWS_REQUIRED_SYMBOLS = List.of(\n"
                     + ",\n".join("        " + quote(s) for s in sorted(WINDOWS_ONLY_EXPORTS)) + ");")
    constants.append("    static final List<String> TEST_SYMBOLS = List.of(\n" + ",\n".join("        " + quote(s) for s in excluded) + ");")
    constants.append("}")
    (sources / "RuntimeExpectations.java").write_text("\n".join(constants) + "\n", encoding="utf-8")
    # Maven copies resources incrementally. Remove outputs from the previous
    # runtime set (including its AOT registrations) before the next lifecycle.
    for namespace in ("korda-mxc", "native-image/io.github.izuloom.korda/mxc"):
        previous = output_root / "classes/META-INF" / namespace
        if previous.is_dir():
            shutil.rmtree(previous)
    return audit


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-root", type=Path, default=ROOT / "modules/mxc/target/native-runtime")
    parser.add_argument("--output-root", type=Path, default=ROOT / "modules/mxc/target")
    parser.add_argument("--abi-manifest", type=Path, default=Path(os.environ.get("MXC_ABI_MANIFEST", ROOT / "eng/native/native-abi.json")))
    parser.add_argument("--upstream", type=Path, default=Path(os.environ.get("MXC_UPSTREAM_SOURCE", os.environ.get("MXC_SOURCE_DIR", ROOT / "target/native-source/mxc"))))
    parser.add_argument("--runtime-set", choices=RUNTIME_SETS, default="linux")
    args = parser.parse_args()
    audit = generate(args.native_root, args.output_root, args.abi_manifest, effective_version(), args.upstream, args.runtime_set)
    print(json.dumps(audit, sort_keys=True))


if __name__ == "__main__":
    main()
