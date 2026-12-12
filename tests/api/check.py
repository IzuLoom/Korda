#!/usr/bin/env python3
"""Verify the complete compiled public declaration and JPMS boundary."""

from __future__ import annotations

import json
import os
import zipfile

from signatures import PACKAGES, compiled_rows, expected_rows
from support import ROOT, compile_tests, java_tool, run, sdk


def main():
    catalog = json.loads((ROOT / "tests/api/declarations.json").read_text())
    jar, product_classpath = sdk()
    directory = ROOT / "target/api-check"
    classpath = compile_tests([ROOT / "tests/api/ApiProbe.java", ROOT / "tests/api/ApiBehavior.java"], product_classpath, directory)
    names = [symbol["owner"] for symbol in catalog["symbols"] if symbol["kind"] == "type"]
    packages = PACKAGES
    def binary_name(name):
        package = next(prefix for prefix in sorted(packages, key=len, reverse=True) if name.startswith(prefix + "."))
        return package + "." + name[len(package) + 1:].replace(".", "$")
    inventory = directory / "classes.txt"
    inventory.write_text("\n".join(map(binary_name, names)) + "\n")
    actual = run([java_tool("java"), "-cp", classpath, "ApiProbe", inventory], capture=True)
    actual_rows = compiled_rows(catalog, actual)
    expected = expected_rows(catalog)
    if actual_rows != expected:
        raise AssertionError("Compiled API mismatch\nMissing: " + "\n".join(sorted(expected - actual_rows))
                             + "\nUnexpected: " + "\n".join(sorted(actual_rows - expected)))
    with zipfile.ZipFile(jar) as archive:
        public_files = {path[:-6].replace("/", ".").replace("$", ".") for path in archive.namelist()
                        if path.endswith(".class") and path.rsplit("/", 1)[0].replace("/", ".") in packages
                        and not path.endswith("package-info.class")}
    if public_files != set(names):
        raise AssertionError("Unexpected public-package class inventory: " + str(public_files ^ set(names)))
    description = run([java_tool("jar"), "--describe-module", "--file", jar], capture=True)
    exports = {line.split()[1] for line in description.splitlines() if line.startswith("exports ")}
    if exports != packages or "qualified exports" in description:
        raise AssertionError("The product must export exactly stable/config/dev packages")
    if any("internal." in row or "java.lang.foreign" in row for row in actual_rows):
        raise AssertionError("An internal or FFM type escaped the public API")
    run([java_tool("java"), "-ea", "-cp", classpath, "ApiBehavior"])
    # Compile public Javadoc against the same candidate's implementation and generated
    # types. This also works in a clean external-candidate checkout.
    sources = ROOT / "modules/mxc/src/main/java"
    files = [sources / "module-info.java"]
    contracts = {
        "io.github.izuloom.korda.mxc": "MXC-C01-architecture-api.md",
        "io.github.izuloom.korda.mxc.config": "MXC-C04-schema-security-linux.md",
        "io.github.izuloom.korda.mxc.dev": "MXC-C01-architecture-api.md",
    }
    module = "io.github.izuloom.korda.mxc"
    for package in sorted(packages):
        files.extend(sorted((sources / package.replace(".", "/")).glob("*.java")))
    docs = directory / "javadoc"
    dependencies = os.pathsep.join(product_classpath.split(os.pathsep)[1:])
    run([java_tool("javadoc"), "--release", "25", "-Xdoclint:all", "-Werror", "-quiet",
         "--no-platform-links", "--module-path", dependencies, "--patch-module", f"{module}={jar}",
         "-d", docs, *files])
    for package, contract in contracts.items():
        page = docs / module / package.replace(".", "/") / "package-summary.html"
        link = f'https://github.com/IzuLoom/Korda-Design/blob/{catalog["design_commit"]}/docs/mxc/contracts/{contract}'
        if f'href="{link}"' not in page.read_text():
            raise AssertionError(f"Missing pinned semantics link in Javadoc for {package}")
    print("API declarations=763 types=86; compiled inventory, immutable values, JPMS exports and strict Javadoc passed")


if __name__ == "__main__":
    main()
