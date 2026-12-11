#!/usr/bin/env python3
"""Run the real native build, matching-CPU smoke, inventory and SBOM gate."""
from __future__ import annotations

import importlib.util
import json
import os
import subprocess
from pathlib import Path
import sys
import tempfile

from build import build, encode, host_runtime, source_date_epoch, verify_runtime
from layout import native_layout_probe
from runtimes import MACOS, WINDOWS, library_name
from reproducible import reproduce
from sbom import build_tool, generate, validate_graph, validate_schema
from source import ROOT, canonical_abi, sha256, source_root


def main() -> int:
    try:
        runtime = host_runtime()
        if runtime is None:
            print("BLOCKED native build: requires a supported operating system and CPU", file=sys.stderr)
            return 2
        requested = os.environ.get("MXC_CI_MACHINE", runtime)
        if requested != runtime:
            print("BLOCKED native build: cross-compilation does not satisfy matching-CPU execution", file=sys.stderr)
            return 2
        source = source_root()
        # One product-commit epoch binds the initial and both fresh builds.
        os.environ["SOURCE_DATE_EPOCH"] = str(source_date_epoch())
        target_dir = Path(os.environ.get("MXC_NATIVE_TARGET_DIR", ROOT / "target/native-build" / runtime))
        output_root = Path(os.environ.get("MXC_NATIVE_OUTPUT_ROOT", ROOT / "modules/mxc/target/native-runtime"))
        result = build(source, runtime, target_dir, output_root)
        verify_runtime(output_root / runtime, runtime)
        abi, _ = canonical_abi(Path(__file__).with_name("native-abi.json"))
        library = target_dir / result["targetTriple"] / "release" / library_name(runtime)
        result["nativeLayout"] = native_layout_probe(ROOT / "target/native-check/layout", abi, library,
                                                     result["rustcExecutable"])
        spec = importlib.util.spec_from_file_location("native_rejections", ROOT / "tests/native-build/rejections.py")
        fixtures = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(fixtures)
        rejections = ROOT / "target/native-check/rejections"
        if runtime == MACOS:
            from macho_checks import check_dylib
            check_dylib(rejections, output_root / runtime, abi, fixtures.rejected)
            subprocess.run([sys.executable, ROOT / "tests/integration/macos/check.py", "--library",
                            output_root / runtime / "native" / library_name(runtime)], cwd=ROOT, check=True)
        elif runtime == WINDOWS:
            from pe_checks import check_dll
            check_dll(rejections, output_root / runtime, abi, fixtures.rejected)
            subprocess.run([sys.executable, ROOT / "tests/integration/windows/check.py", "--library",
                            output_root / runtime / "native" / library_name(runtime)], cwd=ROOT, check=True, timeout=120)
        else:
            fixtures.run(rejections, output_root / runtime, runtime, abi)
        fixtures.producer_rejections(ROOT / "target/native-check/rejections", source)
        changed_layout = json.loads(json.dumps(abi))
        next(entry for entry in changed_layout["entries"] if entry["kind"] == "repr_c_struct")["lp64_layout"]["size"] += 8
        fixtures.rejected(lambda: native_layout_probe(ROOT / "target/native-check/false-layout", changed_layout,
                                                       library, result["rustcExecutable"]), "a false native structure size")
        tool_source = os.environ.get("MXC_CYCLONEDX_SOURCE")
        if not tool_source:
            raise RuntimeError("Set MXC_CYCLONEDX_SOURCE to the exact reviewed cargo-cyclonedx checkout")
        # CycloneDX's tracked fixtures include long filenames. Keep the copy
        # close to the workspace root so Windows Git can inspect every path.
        fixtures.tool_source_rejection(ROOT / "target", Path(tool_source))
        tool_target = Path(os.environ.get("MXC_CYCLONEDX_TARGET_DIR", ROOT / "target/native-tools/cargo-cyclonedx"))
        tool, identity = build_tool(Path(tool_source), tool_target)
        first = generate(source, runtime, tool, identity)
        saved = Path(first["path"]).read_bytes()
        second = generate(source, runtime, tool, identity)
        if saved != Path(second["path"]).read_bytes():
            raise AssertionError("Native SBOM regeneration is not byte deterministic")
        # Independent fault checks establish that completeness is enforced.
        metadata = json.loads((ROOT / "target/native" / runtime / "production-metadata.json").read_text())
        bom = json.loads(saved)
        bom["components"].pop()
        fixtures.rejected(lambda: validate_graph(bom, metadata, source, result["targetTriple"]), "a dropped SBOM component")
        bom = json.loads(saved)
        bom["dependencies"][0]["dependsOn"].pop()
        fixtures.rejected(lambda: validate_graph(bom, metadata, source, result["targetTriple"]), "a dropped production dependency edge")
        result["sbom"] = second
        parent = ROOT / "target/native-check"
        parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="reproduce-", dir=parent) as temporary:
            try:
                reproduction = reproduce(source, runtime, output_root / runtime, Path(temporary) / "fresh")
            finally:
                # Fresh builds use their own physical source/cache directories.
                # Preserve the original graph paths before those directories go.
                (ROOT / "target/native" / runtime / "production-metadata.json").write_bytes(encode(metadata))
        result["reproducibility"] = reproduction
        result["manifestSha256"] = sha256(output_root / runtime / "runtime.json")
        (ROOT / "target/native" / runtime / "provenance.json").write_text(json.dumps(result, sort_keys=True, indent=2) + "\n")
        exports = 50 if runtime == WINDOWS else 48
        print(f"Native build passed on {runtime}: real engine, {exports} exports, complete notices, exact CycloneDX graph and deterministic output")
        print("Other platforms require separate matching-host execution")
        return 0
    except (OSError, ValueError, RuntimeError, AssertionError, subprocess.SubprocessError) as error:
        print("Native build failed: " + str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
