#!/usr/bin/env python3
"""Compare complete runtime inventories from independent fresh build roots."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess

from build import build, source_date_epoch, verify_runtime
from runtimes import library_name
from source import ROOT, PINS, command, sha256, source_root, verify_checkout, verify_source


def snapshot_checkout(source: Path, destination: Path, expected_commit: str, label: str) -> None:
    """Copy verified tracked bytes and their real index, including sparse state."""
    before = verify_checkout(source, expected_commit, label)
    if destination.exists():
        raise RuntimeError("Fresh source destination already exists: " + str(destination))
    command(["git", "init", "--quiet", str(destination)])
    command(["git", "config", "core.autocrlf", "false"], cwd=destination)
    git_dir = Path(command(["git", "rev-parse", "--absolute-git-dir"], cwd=source).strip())
    common = Path(command(["git", "rev-parse", "--git-common-dir"], cwd=source).strip())
    if not common.is_absolute():
        common = (source / common).resolve()
    if (common / "objects/info/alternates").exists():
        raise RuntimeError("Reproduction source must contain its own verified Git objects")
    target_git = destination / ".git"
    shutil.copytree(common / "objects", target_git / "objects", dirs_exist_ok=True)
    shutil.copy2(git_dir / "index", target_git / "index")
    for name in ("shallow",):
        if (common / name).exists():
            shutil.copy2(common / name, target_git / name)
    sparse = subprocess.run(["git", "config", "--get", "core.sparseCheckout"], cwd=source,
                            text=True, capture_output=True)
    if sparse.returncode == 0 and sparse.stdout.strip().lower() == "true":
        pattern = git_dir / "info/sparse-checkout"
        if not pattern.is_file():
            pattern = common / "info/sparse-checkout"
        (target_git / "info").mkdir(exist_ok=True)
        shutil.copy2(pattern, target_git / "info/sparse-checkout")
        command(["git", "config", "core.sparseCheckout", "true"], cwd=destination)
        cone = subprocess.run(["git", "config", "--get", "core.sparseCheckoutCone"], cwd=source,
                              text=True, capture_output=True)
        command(["git", "config", "core.sparseCheckoutCone",
                 cone.stdout.strip() if cone.returncode == 0 else "false"], cwd=destination)
    records = subprocess.check_output(["git", "ls-files", "-t", "-z"], cwd=source)
    for record in records.split(b"\0"):
        if not record:
            continue
        status, relative = record[:1], os.fsdecode(record[2:])
        original, copied = source / relative, destination / relative
        if not original.exists() and not original.is_symlink():
            if status == b"S":
                continue
            raise RuntimeError("Tracked reproduction source is missing: " + relative)
        copied.parent.mkdir(parents=True, exist_ok=True)
        if original.is_symlink():
            copied.symlink_to(os.readlink(original))
        else:
            shutil.copy2(original, copied)
    (target_git / "HEAD").write_bytes((before["commit"] + "\n").encode("ascii"))
    if verify_checkout(source, expected_commit, label) != before or verify_checkout(destination, expected_commit, label) != before:
        raise RuntimeError("Fresh source snapshot does not preserve the exact upstream input")


def snapshot_source(source: Path, destination: Path) -> None:
    before = verify_source(source)
    snapshot_checkout(source, destination, PINS["upstreamCommit"], "MXC")
    if verify_source(destination) != before:
        raise RuntimeError("Fresh MXC source snapshot changed its fixed cohort")


def snapshot_cargo_home(source: Path, destination: Path) -> None:
    """Copy offline dependency inputs without build outputs or credentials."""
    if destination.exists():
        raise RuntimeError("Fresh Cargo input destination already exists")
    destination.mkdir(parents=True)
    for name in ("registry", "git", "config", "config.toml"):
        original = source / name
        if original.is_dir():
            shutil.copytree(original, destination / name, symlinks=True)
        elif original.is_file():
            shutil.copy2(original, destination / name)


def inventory(directory: Path) -> dict[str, str]:
    if any(path.is_symlink() for path in directory.rglob("*")):
        raise RuntimeError("Reproducibility output contains a symbolic link")
    return {path.relative_to(directory).as_posix(): sha256(path)
            for path in sorted(directory.rglob("*")) if path.is_file()}


def reproduce(source: Path, runtime_id: str, reference: Path, destination: Path) -> dict:
    """Always build twice with distinct source, registry and target paths."""
    if destination.exists():
        raise RuntimeError("Reproducibility root must be fresh: " + str(destination))
    destination.mkdir(parents=True)
    verify_runtime(reference, runtime_id)
    expected = inventory(reference)
    epoch = source_date_epoch()
    original_home = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")).resolve()
    previous = {key: os.environ.get(key) for key in ("CARGO_HOME", "SOURCE_DATE_EPOCH")}
    result = {"runtimeId": runtime_id, "sourceDateEpoch": epoch,
              "upstreamCommit": PINS["upstreamCommit"], "reference": str(reference.resolve()),
              "referenceInventory": expected, "rounds": []}
    try:
        for number in (1, 2):
            root = destination / ("round-" + str(number))
            copied_source, copied_home = root / "source", root / "cargo-home"
            snapshot_source(source, copied_source)
            snapshot_cargo_home(original_home, copied_home)
            os.environ["CARGO_HOME"] = str(copied_home.resolve())
            os.environ["SOURCE_DATE_EPOCH"] = str(epoch)
            provenance = build(copied_source, runtime_id, root / "cargo-target", root / "runtime")
            output = root / "runtime" / runtime_id
            verify_runtime(output, runtime_id)
            actual = inventory(output)
            if actual != expected:
                changed = sorted(name for name in set(actual) | set(expected)
                                 if actual.get(name) != expected.get(name))
                raise AssertionError("Fresh native runtime differs from the reference: " + ", ".join(changed))
            library = (output / "native" / library_name(runtime_id)).read_bytes()
            for mapping in provenance["pathRemapping"]:
                path = Path(mapping["physical"])
                spellings = {str(path), path.as_posix()}
                if any(value.encode(encoding) in library for value in spellings
                       for encoding in ("utf-8", "utf-16-le")):
                    raise AssertionError("Native payload retains a physical producer path")
            result["rounds"].append({"directory": str(root.resolve()), "inventory": actual,
                                     "compiler": provenance["rustcExecutable"],
                                     "pathRemapping": provenance["pathRemapping"]})
        result["comparedFiles"] = len(expected)
        result["status"] = "passed"
        (destination / "reproducibility.json").write_text(json.dumps(result, sort_keys=True, indent=2) + "\n")
        return result
    finally:
        for key, value in previous.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source")
    parser.add_argument("--runtime-id", choices=tuple(PINS["targets"]), required=True)
    parser.add_argument("--reference", type=Path, required=True)
    parser.add_argument("--output-root", type=Path, required=True)
    args = parser.parse_args()
    result = reproduce(source_root(args.source), args.runtime_id, args.reference, args.output_root)
    print(json.dumps({key: result[key] for key in ("status", "runtimeId", "comparedFiles", "sourceDateEpoch")}))


if __name__ == "__main__":
    main()
