#!/usr/bin/env python3
"""Compare an installed Windows SDK with the C ABI from its verified native artifact."""
from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

from check import ROOT, SCENARIOS, Workload, argument_parser, require, sha256, verify_host, write_evidence

sys.path.insert(0, str(ROOT))
from eng.build.commands import java_tool
sys.path.insert(0, str(ROOT / "tests/consumer"))
from runtime_host import private_temp_root

RUNTIME_RESOURCE = "META-INF/korda-mxc/windows-x86_64/native/mxc_ffi.dll"


def installed_library(classpath, expected_digest):
    libraries = []
    for item in classpath.split(os.pathsep):
        jar = Path(item)
        if jar.suffix != ".jar":
            continue
        with zipfile.ZipFile(jar) as archive:
            entries = [entry for entry in archive.infolist() if entry.filename == RUNTIME_RESOURCE]
            libraries.extend(archive.read(entry) for entry in entries)
    require(len(libraries) == 1 and sha256(libraries[0]) == expected_digest,
            "The installed classpath must contain the verified runtime exactly once")
    return libraries[0]


def expected_rows(c):
    support = c["platformSupport"]
    telemetry = c["telemetry"]
    rows = [
        "support " + str(support["isSupported"]).lower() + " " + ",".join(sorted(support["availableMethods"])),
        f"telemetry {telemetry['consent']} {telemetry['policy']} {str(telemetry['needsPrompt']).lower()} "
        f"{telemetry['requestResult']} {telemetry['presentations']}",
        "foreign-backend UNSUPPORTED_CONTAINMENT",
    ]
    for backend in c["backends"]:
        rows.append(f"backend {backend['backend']} {backend.get('tier') or '-'} "
                    + ",".join(sorted(backend.get("capabilities", []))))
    for name, record in c["observations"].items():
        if name == "backend-unavailable":
            rows.append("backend-unavailable BACKEND_UNAVAILABLE")
        elif name == "pty-unsupported":
            rows.append("pty-unsupported UNSUPPORTED_CONTAINMENT")
        else:
            rows.append(f"{name} {record['exitCode']} {str(record['timedOut']).lower()} "
                        f"{record['stdoutSha256']} {record['stderrSha256']}")
    return rows


def main():
    parser = argument_parser(__doc__)
    parser.add_argument("--classpath", required=True, help="Installed candidate and its resolved dependencies")
    parser.add_argument("--library-sha256", required=True)
    parser.add_argument("--evidence", type=Path)
    args = parser.parse_args()
    verify_host()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="consumer-", dir=output) as temporary:
        work = Path(temporary)
        fixture = work / "fixture"
        fixture.mkdir()
        workload = Workload(fixture)
        workload.build()
        for name in SCENARIOS:
            spec = workload.case(name)
            (fixture / (name + ".command")).write_text(spec["process"]["commandLine"], encoding="utf-8")
            (fixture / (name + ".json")).write_text(json.dumps(spec), encoding="utf-8")
        library = work / "mxc_ffi.dll"
        library.write_bytes(installed_library(args.classpath, args.library_sha256))
        results = work / "c.json"
        command = [sys.executable, Path(__file__).with_name("check.py"), "--output", work,
                   "--library", library, "--fixture-dir", fixture, "--evidence", results]
        if args.require_processcontainer:
            command.append("--require-processcontainer")
        subprocess.run(command, check=True, timeout=90)
        c = json.loads(results.read_text(encoding="utf-8"))

        classes = work / "classes"
        classes.mkdir()
        subprocess.run([java_tool("javac"), "--release", "25", "-encoding", "UTF-8", "-Xlint:all", "-Werror",
                        "-cp", args.classpath, "-d", classes, Path(__file__).with_name("ProcessContainer.java"),
                        Path(__file__).with_name("WindowsDeadline.java")],
                       check=True, timeout=45)
        with tempfile.TemporaryDirectory(prefix=".korda-windows-", dir=private_temp_root()) as temporary_cache:
            cache = Path(temporary_cache)
            stdout = subprocess.check_output([java_tool("java"), "--enable-native-access=ALL-UNNAMED",
                                             "-Dstdout.encoding=UTF-8",
                                             "-cp", str(classes) + os.pathsep + args.classpath, "ProcessContainer",
                                             fixture, *c["observations"]],
                                            encoding="utf-8", env=dict(os.environ, XDG_CACHE_HOME=str(cache)), timeout=90)
            library_row, *actual = stdout.splitlines()
            require(library_row.startswith("library "), "Missing loaded-library identity")
            loaded = Path(library_row.removeprefix("library ")).resolve(strict=True)
            require(loaded.is_relative_to(cache) and sha256(loaded.read_bytes()) == args.library_sha256,
                    "The SDK must load the identical native bytes from the installed Maven artifact")
        expected = sorted(expected_rows(c))
        require(sorted(actual) == expected, f"C and Java behavior differs. Java: {actual!r}; C: {expected!r}")
    if args.evidence:
        write_evidence(args.evidence, {"native": c, "java": actual,
                                       "javaDeadlineSemantics": "separate" in c["observations"]})
    print(f"Packaged Windows SDK and C ABI agree on {', '.join(c['observations'])}; "
          f"native SHA-256 {args.library_sha256}")


if __name__ == "__main__":
    main()
