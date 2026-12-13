#!/usr/bin/env python3
"""Compare the installed Java SDK with the C ABI in its verified Seatbelt library."""
import argparse
import hashlib
import os
import shlex
from pathlib import Path
import subprocess
import sys
import tempfile

from check import Reference, ROOT, require, seatbelt

sys.path.insert(0, str(ROOT / "tests/consumer"))
from runtime_host import host_runtime, private_temp_root
sys.path.insert(0, str(ROOT / "tests/api"))
from support import java_tool


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classpath", required=True, help="Installed candidate and resolved dependencies")
    parser.add_argument("--library-sha256", required=True, help="Digest of the dylib in the installed artifact")
    args = parser.parse_args()
    require(host_runtime()[0] == "macos-aarch64", "Apple Silicon macOS is required")
    with tempfile.TemporaryDirectory(prefix=".korda-seatbelt-", dir=private_temp_root()) as work:
        cache = Path(work) / "cache"
        cache.mkdir(mode=0o700)
        environment = dict(os.environ, XDG_CACHE_HOME=str(cache))
        marker = Path(work).resolve() / "policy-marker"
        marker.write_bytes(b"seatbelt-policy-control\n")
        consumer = Path(__file__).with_name("Seatbelt.java")
        subprocess.run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror",
                        "-cp", args.classpath, "-d", work, consumer], check=True)
        output = subprocess.check_output([java_tool("java"), "--enable-native-access=ALL-UNNAMED",
                                         "-cp", work + os.pathsep + args.classpath, "Seatbelt", str(marker),
                                         "/bin/cat " + shlex.quote(str(marker))],
                                        text=True, env=environment, timeout=90)
        library_row, *records = output.strip().splitlines()
        require(library_row.startswith("library "), "Missing SDK library identity")
        library = Path(library_row.removeprefix("library ")).resolve(strict=True)
        require(library.is_relative_to(cache) and hashlib.sha256(library.read_bytes()).hexdigest() == args.library_sha256,
                "SDK loaded different native bytes than those installed from Maven")
        expected = seatbelt(Reference(library), marker)
        rows = [row.split() for row in records]
        require(len(rows) == len(expected) and {row[0]: tuple(row[1:]) for row in rows} == expected,
                f"Java and native exit, timeout or stdout/stderr hashes differ: {records}; expected {expected}")
        print(f"Packaged Java and C Seatbelt parity passed: {', '.join(expected)}; native SHA-256 {args.library_sha256}")


if __name__ == "__main__":
    main()
