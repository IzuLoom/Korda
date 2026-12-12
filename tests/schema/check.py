#!/usr/bin/env python3
"""Compare the schema component and its public entrypoints on the JVM and Native Image."""
from __future__ import annotations

import argparse
import importlib.metadata
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/build"))
from check import maven, toolchain
from commands import java_tool, native_executable

MODULE = ROOT / "modules/mxc"
PACKAGE = MODULE / "src/main/java/io/github/izuloom/korda/mxc"


def run(*arguments):
    subprocess.run(arguments, cwd=ROOT, check=True)


def compile_component(directory, upstream, dependencies):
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
    run(java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "-cp", dependencies,
        "-d", classes, *sources)
    return classes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jvm-only", action="store_true", help="Run only the JVM portion of the check")
    arguments = parser.parse_args()
    candidate = os.environ.get("MXC_CANDIDATE_JAR")
    declared = ("MXC_CANDIDATE_SHA256", "MXC_CANDIDATE_VERSION", "MXC_CANDIDATE_POM")
    if not candidate and (candidate is not None or any(name in os.environ for name in declared)):
        raise ValueError("Schema candidate identity requires MXC_CANDIDATE_JAR")
    if candidate:
        # A component-only checkout can still compile and verify its source.
        # Only external packaged candidates need the cross-check on artifact identity.
        sys.path.insert(0, str(ROOT))
        from eng.package.candidate_identity import verify_candidate
        product = Path(candidate).resolve(strict=True)
        digest = verify_candidate(product, sha256=os.environ.get("MXC_CANDIDATE_SHA256"),
                                  version=os.environ.get("MXC_CANDIDATE_VERSION"),
                                  pom=os.environ.get("MXC_CANDIDATE_POM"))
        print("Schema candidate SHA-256=" + digest, flush=True)
    from corpus import generate

    toolchain()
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
        if not candidate:
            product = compile_component(directory, upstream, dependencies)
        product_cp = os.pathsep.join([str(product), dependencies])
        tests = directory / "tests"
        tests.mkdir()
        run(java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "-cp", product_cp,
            "-d", tests, *source, ROOT / "tests/schema/SchemaBehavior.java", ROOT / "tests/schema/SchemaSuite.java")
        cp = str(tests) + os.pathsep + product_cp
        run(java_tool("java"), "-ea", "-cp", cp, "SchemaSuite")
        if not arguments.jvm_only:
            binary = directory / "schema-suite"
            run(java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
                "-cp", cp, "SchemaSuite", binary)
            run(native_executable(binary))


if __name__ == "__main__":
    main()
