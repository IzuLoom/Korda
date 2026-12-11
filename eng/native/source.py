"""Verify the immutable upstream input without changing its tracked files."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from eng.build.commands import maven_options

PINS = json.loads((Path(__file__).with_name("pins.json")).read_text())


def command(args: list[str], *, cwd: Path | None = None, env: dict | None = None) -> str:
    args = list(map(str, args))
    completed = subprocess.run(args, cwd=cwd, env=env, encoding="utf-8",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if completed.returncode:
        raise RuntimeError(f"Command failed ({completed.returncode}): {shlex.join(args)}\n"
                           + (completed.stdout + completed.stderr)[-8000:])
    return completed.stdout


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def source_root(argument: str | None = None) -> Path:
    selected = argument or os.environ.get("MXC_SOURCE_DIR")
    return Path(selected).resolve() if selected else ROOT / "target/native-source/mxc"


def fetch_source(destination: Path) -> None:
    """Provision a clean source checkout, for build hosts without one already."""
    if destination.exists():
        verify_source(destination)
        return
    destination.parent.mkdir(parents=True, exist_ok=True)
    command(["git", "init", "--quiet", str(destination)])
    command(["git", "config", "core.autocrlf", "false"], cwd=destination)
    command(["git", "remote", "add", "origin", PINS["upstreamRepository"]], cwd=destination)
    command(["git", "fetch", "--depth=1", "origin", PINS["upstreamCommit"]], cwd=destination)
    command(["git", "checkout", "--detach", PINS["upstreamCommit"]], cwd=destination)
    verify_source(destination)


def verify_checkout(source: Path, expected_commit: str, label: str) -> dict:
    """Verify the exact commit, index, and every materialized tracked byte."""
    if not source.is_dir():
        raise RuntimeError("Missing pinned " + label + " checkout")
    actual = command(["git", "rev-parse", "HEAD"], cwd=source).strip()
    if actual != expected_commit:
        raise RuntimeError("Wrong " + label + " source commit: " + actual)
    if command(["git", "diff-index", "--cached", "--raw", "HEAD", "--"], cwd=source).strip():
        raise RuntimeError(label + " index differs from the pinned commit")
    changes = command(["git", "status", "--porcelain", "--untracked-files=no"], cwd=source).splitlines()
    if changes:
        raise RuntimeError("Tracked " + label + " source files are modified\n" + "\n".join(changes[:3]))
    # Git status may trust assume-unchanged/skip-worktree bits. Hash every
    # materialized tracked input independently, while allowing genuinely absent
    # sparse entries to remain absent rather than inventing replacement files.
    flags = {os.fsdecode(row[2:]): row[:1] for row in subprocess.check_output(
        ["git", "ls-files", "-t", "-z"], cwd=source).split(b"\0") if row}
    materialized = []
    for row in subprocess.check_output(["git", "ls-files", "--stage", "-z"], cwd=source).split(b"\0"):
        if not row:
            continue
        identity, raw_path = row.split(b"\t", 1)
        mode, expected, stage = identity.split()
        path = source / os.fsdecode(raw_path)
        if stage != b"0":
            raise RuntimeError(label + " source contains an unresolved index entry")
        if not path.exists() and not path.is_symlink():
            if flags[os.fsdecode(raw_path)] == b"S":
                continue
            raise RuntimeError("Tracked " + label + " source input is missing: " + os.fsdecode(raw_path))
        if mode == b"120000":
            if not path.is_symlink():
                raise RuntimeError("Tracked " + label + " symbolic link type changed")
            content = os.fsencode(os.readlink(path))
        elif mode in {b"100644", b"100755"}:
            if path.is_symlink() or not path.is_file():
                raise RuntimeError("Tracked " + label + " source file type changed")
            # Windows has no POSIX execute bit. Its executable mode is checked
            # above against the pinned Git tree, while materialized bytes and
            # file types are checked on every host.
            if os.name != "nt" and bool(path.stat().st_mode & 0o111) != (mode == b"100755"):
                raise RuntimeError("Tracked " + label + " source executable mode changed")
            content = path.read_bytes()
        else:
            raise RuntimeError("Unreviewed tracked " + label + " source entry type")
        observed = hashlib.sha1(b"blob " + str(len(content)).encode() + b"\0" + content).hexdigest()
        if observed != expected.decode():
            raise RuntimeError("Tracked " + label + " source bytes changed: " + os.fsdecode(raw_path))
        materialized.append([os.fsdecode(raw_path), mode.decode(), observed])
    inventory = json.dumps(materialized, ensure_ascii=True, separators=(",", ":")).encode()
    return {"commit": actual, "tree": command(["git", "rev-parse", "HEAD^{tree}"], cwd=source).strip(),
            "materializedFiles": len(materialized), "materializedSha256": hashlib.sha256(inventory).hexdigest()}


def verify_source(source: Path) -> dict:
    identity = verify_checkout(source, PINS["upstreamCommit"], "MXC")
    lock = source / "src/Cargo.lock"
    data = lock.read_bytes()
    git_blob = hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()
    if git_blob != PINS["cargoLockGitBlob"]:
        raise RuntimeError("Pinned Cargo.lock bytes do not match the upstream Git blob")
    workspace = (source / "src/Cargo.toml").read_text()
    if f'version = "{PINS["nativeVersion"]}"' not in workspace:
        raise RuntimeError("Upstream workspace native version changed")
    return {"upstreamCommit": identity["commit"], "sourceTree": identity["tree"],
            "materializedFiles": identity["materializedFiles"], "materializedSha256": identity["materializedSha256"],
            "cargoLockSha256": sha256(lock)}


def effective_version() -> str:
    """Read Maven's effective model, including a disposable candidate stamp."""
    # Help 3.5.1 EvaluateMojo resolves the literal prefix "help:evaluate" a
    # second time, even after a fully qualified invocation. EffectivePomMojo
    # serializes Maven's actual model without that unrelated metadata lookup.
    parent = ROOT / "target"
    parent.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="mxc-effective-pom-", dir=parent) as temporary:
        output = Path(temporary) / "effective-pom.xml"
        wrapper = ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw")
        command([str(wrapper), *maven_options(),
                 "-q", "-N", "-f", str(ROOT / "modules/mxc/pom.xml"),
                 "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom",
                 "-Doutput=" + str(output)], cwd=ROOT)
        try:
            model = ET.parse(output).getroot()
        except (OSError, ET.ParseError) as error:
            raise RuntimeError("Maven did not produce a valid effective product POM") from error
    namespace = "{http://maven.apache.org/POM/4.0.0}"
    if model.tag != namespace + "project":
        raise RuntimeError("Maven effective POM is not a single product model")
    coordinates = {}
    for name in ("groupId", "artifactId", "version"):
        entries = model.findall(namespace + name)
        if len(entries) != 1 or not entries[0].text:
            raise RuntimeError("Maven effective product POM has missing or ambiguous " + name)
        coordinates[name] = entries[0].text.strip()
    if (coordinates["groupId"], coordinates["artifactId"]) != ("io.github.izuloom.korda", "mxc"):
        raise RuntimeError("Maven effective POM belongs to a different product")
    value = coordinates["version"]
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,255}", value):
        raise RuntimeError(f"Maven returned an invalid effective product version: {value!r}")
    return value


def canonical_abi(path: Path) -> tuple[dict, str]:
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError("Duplicate ABI key: " + key)
            result[key] = value
        return result
    def reject_constant(value):
        raise ValueError("Non-JSON ABI number: " + value)
    data = json.loads(path.read_text(), object_pairs_hook=unique, parse_constant=reject_constant)
    if data["upstream"]["commit"] != PINS["upstreamCommit"]:
        raise RuntimeError("ABI source cohort differs from the fixed engine commit")
    encoded = json.dumps(data, sort_keys=True, separators=(",", ":"),
                         ensure_ascii=True, allow_nan=False).encode()
    return data, hashlib.sha256(encoded).hexdigest()
