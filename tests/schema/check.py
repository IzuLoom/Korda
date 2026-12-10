#!/usr/bin/env python3
"""Compare the schema component and its public entrypoints on the JVM and Native Image."""
from __future__ import annotations

import argparse
import hashlib
import importlib.metadata
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/build"))
from check import maven, toolchain

from corpus import generate

MODULE = ROOT / "modules/mxc"
PACKAGE = MODULE / "src/main/java/io/github/izuloom/korda/mxc"


def run(*arguments):
    subprocess.run(arguments, cwd=ROOT, check=True)


def compile_component(jdk, directory, upstream, dependencies):
    """Compile the actual schema/config and consuming value declarations in isolation."""
    run(sys.executable, ROOT / "eng/generate/schema/generate.py", "--upstream", upstream)
    generated = MODULE / "target/generated-sources"
    sources = [
        *sorted((PACKAGE / "config").glob("*.java")),
        *sorted((PACKAGE / "internal/json").glob("*.java")),
        PACKAGE / "internal/policy/PolicyHelpers.java",
        *(PACKAGE / "dev" / (name + ".java") for name in
          ("DevContainerRequest", "ExactRequest", "JsonOptions", "TestFeature")),
        *sorted((generated / "mxc-schema").rglob("*.java")),
        *sorted((generated / "mxc-schema-dev").rglob("*.java")),
    ]
    classes = directory / "product"
    classes.mkdir()
    run(jdk / "javac", "--release", "25", "-Xlint:all", "-Werror", "-cp", dependencies,
        "-d", classes, *sources)
    return classes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jvm-only", action="store_true", help="Run only the JVM portion of the check")
    arguments = parser.parse_args()
    jdk = toolchain()
    if importlib.metadata.version("jsonschema") != "4.26.0":
        raise RuntimeError("The independent oracle requires Python jsonschema==4.26.0")
    upstream = os.environ.get("MXC_UPSTREAM_SOURCE") or os.environ.get("MXC_SOURCE_DIR")
    if not upstream:
        raise RuntimeError("Set MXC_SOURCE_DIR to the pinned upstream checkout")
    upstream = Path(upstream).resolve()
    os.environ["MXC_UPSTREAM_SOURCE"] = str(upstream)
    run(sys.executable, "-m", "unittest", "discover", "-s", "tests/schema", "-p", "test_*.py", "-v")
    output = ROOT / "target/schema-check"
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as temporary:
        directory = Path(temporary)
        source = generate(ROOT, upstream, directory)
        cp_file = directory / "classpath.txt"
        maven("-f", MODULE / "pom.xml",
              "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
              "-DincludeScope=compile", "-Dmdep.outputFile=" + str(cp_file))
        dependencies = cp_file.read_text().strip()
        candidate = os.environ.get("MXC_CANDIDATE_JAR")
        if candidate:
            product = Path(candidate).resolve(strict=True)
            print("Schema candidate SHA-256=" + hashlib.sha256(product.read_bytes()).hexdigest(), flush=True)
        else:
            product = compile_component(jdk, directory, upstream, dependencies)
        product_cp = os.pathsep.join([str(product), dependencies])
        tests = directory / "tests"
        tests.mkdir()
        run(jdk / "javac", "--release", "25", "-Xlint:all", "-Werror", "-cp", product_cp,
            "-d", tests, *source, ROOT / "tests/schema/SchemaBehavior.java", ROOT / "tests/schema/SchemaSuite.java")
        cp = str(tests) + os.pathsep + product_cp
        run(jdk / "java", "-ea", "-cp", cp, "SchemaSuite")
        if not arguments.jvm_only:
            binary = directory / "schema-suite"
            run(jdk / "native-image", "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
                "-cp", cp, "SchemaSuite", binary)
            run(binary)


if __name__ == "__main__":
    main()
