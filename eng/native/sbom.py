#!/usr/bin/env python3
"""Generate a pinned CycloneDX 1.6 BOM from the actual native production graph."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import tomllib

from dependencies import production_metadata
from source import ROOT, PINS, command, sha256, source_root, verify_checkout, verify_source

SCHEMA_HASHES = {
    "bom-1.6.schema.json": "3e92dddbc30cf7f6a02b80f0942b1a4cfd4fb1c26f1dfc4310afa9d613cafb93",
    "spdx.schema.json": "baa9d3bd1ed57b6751b0887edead6b5063ff53ff7429cf85d476c6c94af0166e",
    "jsf-0.82.schema.json": "8bae002c25e723db7ee1f26afde680ae1a2b1a8f6b4b4b0fd65dc3becb090aae",
}


def validate_schema(bom: dict) -> None:
    from jsonschema import Draft7Validator, FormatChecker
    from referencing import Registry, Resource
    schemas = []
    for name, expected in SCHEMA_HASHES.items():
        path = Path(__file__).parent / "schemas" / name
        if sha256(path) != expected:
            raise RuntimeError("Pinned official CycloneDX schema changed: " + name)
        schemas.append(json.loads(path.read_text()))
    # The registry has no network retrieval callback; every reference is pinned.
    registry = Registry().with_resources((schema["$id"], Resource.from_contents(schema)) for schema in schemas)
    Draft7Validator(schemas[0], registry=registry, format_checker=FormatChecker()).validate(bom)


def validate_graph(bom: dict, metadata: dict, source: Path, target: str) -> None:
    subject = bom["metadata"]["component"]
    if (subject["name"], subject["version"], subject["type"]) != ("mxc_ffi", PINS["nativeVersion"], "library"):
        raise RuntimeError("Native SBOM subject is not the exact mxc_ffi library")
    if bom["metadata"]["tools"] != [{"vendor": "CycloneDX", "name": "cargo-cyclonedx", "version": PINS["sbom"]["version"]}]:
        raise RuntimeError("Native SBOM tool version changed")
    if {"name": "cdx:rustc:sbom:target:triple", "value": target} not in bom["metadata"].get("properties", []):
        raise RuntimeError("Native SBOM has no exact target association")
    components = [subject, *bom.get("components", [])]
    expected = {package["id"]: package for package in metadata["packages"]}
    actual = {component["bom-ref"]: component for component in components}
    if len(actual) != len(components) or set(actual) != set(expected):
        raise RuntimeError("Native SBOM component set differs from the production Cargo closure")
    wanted_edges = {node["id"]: set(node["dependencies"]) for node in metadata["resolve"]["nodes"]}
    actual_edges = {node["ref"]: set(node.get("dependsOn", [])) for node in bom.get("dependencies", [])}
    if len(actual_edges) != len(bom.get("dependencies", [])) or actual_edges != wanted_edges:
        raise RuntimeError("Native SBOM dependency edges differ from the production Cargo closure")
    lock = tomllib.loads((source / "src/Cargo.lock").read_text())
    checksums = {(row["name"], row["version"]): row.get("checksum") for row in lock["package"]}
    for identity, package in expected.items():
        component = actual[identity]
        if (component["name"], component["version"]) != (package["name"], package["version"]):
            raise RuntimeError("Native SBOM component identity changed")
        expressions = [row.get("expression") for row in component.get("licenses", [])]
        if package["license"].replace("/", " OR ") not in expressions:
            raise RuntimeError("Native SBOM lost a declared license: " + package["name"])
        checksum = checksums[(package["name"], package["version"])]
        if checksum and {"alg": "SHA-256", "content": checksum} not in component.get("hashes", []):
            raise RuntimeError("Native SBOM lost a locked source checksum: " + package["name"])


def build_tool(tool_source: Path, target_dir: Path) -> tuple[Path, dict]:
    before = verify_checkout(tool_source, PINS["sbom"]["sourceCommit"], "cargo-cyclonedx")
    lock_hash = sha256(tool_source / "Cargo.lock")
    environment = dict(os.environ)
    environment.pop("CARGO", None)
    subprocess.run(["cargo", "build", "--manifest-path", str(tool_source / "Cargo.toml"),
                    "--locked", "--offline", "--release", "-p", "cargo-cyclonedx", "--target-dir", str(target_dir)],
                   check=True, env=environment)
    if verify_checkout(tool_source, PINS["sbom"]["sourceCommit"], "cargo-cyclonedx") != before or sha256(tool_source / "Cargo.lock") != lock_hash:
        raise RuntimeError("cargo-cyclonedx build mutated its pinned source or lockfile")
    binary = target_dir / "release" / ("cargo-cyclonedx.exe" if os.name == "nt" else "cargo-cyclonedx")
    version = command([str(binary), "cyclonedx", "--version"]).strip()
    if version != "cargo-cyclonedx-cyclonedx " + PINS["sbom"]["version"]:
        raise RuntimeError("Unexpected cargo-cyclonedx executable version: " + version)
    return binary, {"sourceCommit": before["commit"], "sourceTree": before["tree"],
                    "materializedFiles": before["materializedFiles"], "materializedSha256": before["materializedSha256"],
                    "cargoLockSha256": lock_hash,
                    "version": version, "binarySha256": sha256(binary)}


def generate(source: Path, runtime_id: str, tool: Path, tool_identity: dict,
             output_root: Path | None = None) -> dict:
    before = verify_source(source)
    target = PINS["targets"][runtime_id]
    metadata, _ = production_metadata(source, target)
    epoch = int(os.environ.get("SOURCE_DATE_EPOCH") or command(["git", "show", "-s", "--format=%ct", "HEAD"], cwd=ROOT))
    crate = source / "src/ffi/mxc_ffi"
    output = crate / "mxc_ffi_cdylib-staticlib-lib.cdx.json"
    output.unlink(missing_ok=True)
    parent = ROOT / "target"
    parent.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="mxc-native-sbom-", dir=parent) as temporary:
        view = Path(temporary) / "production-metadata.json"
        view.write_text(json.dumps({"manifestPath": str(crate / "Cargo.toml"), "targetTriple": target, "metadata": metadata}))
        adapter = Path(__file__).with_name("metadata_adapter.py").resolve()
        environment = {**os.environ, "CARGO_NET_OFFLINE": "true", "SOURCE_DATE_EPOCH": str(epoch),
                       "CARGO": str(adapter),
                       "MXC_REAL_CARGO": shutil.which("cargo"), "MXC_CARGO_METADATA_VIEW": str(view)}
        if os.name == "nt":
            shim = Path(temporary) / "metadata_adapter.cmd"
            shim.write_bytes(b'@"%MXC_METADATA_PYTHON%" "%MXC_METADATA_ADAPTER%" %*\r\n')
            environment.update(CARGO=str(shim), MXC_METADATA_PYTHON=sys.executable, MXC_METADATA_ADAPTER=str(adapter))
        subprocess.run([str(tool), "cyclonedx", "--manifest-path", str(crate / "Cargo.toml"),
                        "--describe", "binaries", "--format", "json", "--spec-version", "1.6",
                        "--target", target, "--no-build-deps"], check=True, env=environment)
    candidates = list(crate.glob("*.cdx.json"))
    if candidates != [output]:
        raise RuntimeError("Missing or duplicate mxc_ffi cdylib SBOM output")
    if verify_source(source) != before:
        raise RuntimeError("Native SBOM generation mutated pinned source or Cargo.lock")
    bom = json.loads(output.read_text())
    validate_graph(bom, metadata, source, target)
    # These are the only permitted transformations of the generator's BOM.
    bom.pop("serialNumber", None)
    bom["metadata"]["timestamp"] = datetime.fromtimestamp(epoch, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    validate_schema(bom)
    output_root = output_root or ROOT / "target/release/sbom"
    output_root.mkdir(parents=True, exist_ok=True)
    destination = output_root / ("native-" + runtime_id + ".cdx.json")
    destination.write_text(json.dumps(bom, sort_keys=True, separators=(",", ":"), ensure_ascii=True, allow_nan=False) + "\n",
                           encoding="utf-8", newline="\n")
    return {**before, "runtimeId": runtime_id, "targetTriple": target, "sourceDateEpoch": epoch,
            "tool": tool_identity, "productionPackages": len(metadata["packages"]),
            "sha256": sha256(destination), "path": str(destination)}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source")
    parser.add_argument("--runtime-id", required=True, choices=tuple(PINS["targets"]))
    parser.add_argument("--tool-source", type=Path, default=os.environ.get("MXC_CYCLONEDX_SOURCE"))
    parser.add_argument("--tool-target-dir", type=Path, default=ROOT / "target/native-tools/cargo-cyclonedx")
    parser.add_argument("--output-root", type=Path)
    args = parser.parse_args()
    if not args.tool_source:
        parser.error("Set MXC_CYCLONEDX_SOURCE or --tool-source to the pinned cargo-cyclonedx checkout")
    tool, identity = build_tool(args.tool_source.resolve(), args.tool_target_dir.resolve())
    result = generate(source_root(args.source), args.runtime_id, tool, identity, args.output_root)
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
