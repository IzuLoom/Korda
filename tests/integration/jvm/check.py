#!/usr/bin/env python3
"""Run the JUnit 6 matrix and real installed-artifact classpath/JPMS consumers."""

from __future__ import annotations

import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/api"))
from support import compile_tests, java_tool, maven, run
sys.path.insert(0, str(ROOT))
from eng.build.check_task import BACKENDS, CHECKS
from eng.release.products import unique_keys


def backend_scope():
    registered = CHECKS["mxc-jvm-tests"]["backends"]
    profile = os.environ.get("MXC_CI_VALIDATION_PROFILE", "full")
    if profile not in ("full", "local-linux-integration", "hosted-linux-integration"):
        raise ValueError("Unknown JVM validation profile: " + profile)
    selected_json = os.environ.get("MXC_CI_BACKEND_PROFILES")
    deferred_json = os.environ.get("MXC_CI_DEFERRED_PROFILES")
    if profile != "full" and (selected_json is None or deferred_json is None):
        raise ValueError("A scoped JVM run requires explicit selected and deferred backends")
    selected = registered.copy() if selected_json is None else json.loads(selected_json)
    deferred = {} if deferred_json is None else json.loads(deferred_json, object_pairs_hook=unique_keys)
    if (not isinstance(selected, list) or any(name not in registered for name in selected)
            or len(set(selected)) != len(selected)):
        raise ValueError("Unknown or duplicate JVM backend selection")
    if (not isinstance(deferred, dict) or any(name not in registered or not isinstance(reason, str)
            or not reason.strip() for name, reason in deferred.items()) or set(selected) & deferred.keys()):
        raise ValueError("Invalid or conflicting JVM backend deferrals")
    for name in registered:
        if name in selected or name in deferred:
            continue
        # The full dispatcher removes backends missing their commands before invoking us.
        missing = [command for command in BACKENDS[name]["commands"] if not shutil.which(command)]
        if profile != "full" or not missing:
            raise ValueError("No JVM selection or prerequisite observation for " + name)
        deferred[name] = "Missing executables: " + ", ".join(missing)
    return profile, selected, deferred


def readback_context(scope=None, *, require_backend_scope=True):
    """Honor the canonical public-readback protocol without a source-build fallback."""
    names = ("PROTOCOL", "REPOSITORY", "VERSION", "SHA256", "SOURCE", "RESULT")
    values = {name: os.environ.get("MXC_CANDIDATE_" + name) for name in names}
    if not any(values[name] for name in ("PROTOCOL", "REPOSITORY", "RESULT")):
        return None
    if not all(values.values()) or values["PROTOCOL"] != "1":
        raise ValueError("Incomplete or unsupported downloaded-artifact protocol")
    if require_backend_scope:
        profile, selected, deferred = scope if scope is not None else backend_scope()
        if profile != "full" or deferred or set(selected) != set(CHECKS["mxc-jvm-tests"]["backends"]):
            raise ValueError("Public readback through the JVM matrix requires the full JVM backend scope")
    if (not re.fullmatch(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)", values["VERSION"])
            or values["VERSION"] == "0.1.0" or not re.fullmatch(r"[0-9a-f]{64}", values["SHA256"])
            or not re.fullmatch(r"[0-9a-f]{40}", values["SOURCE"])):
        raise ValueError("Downloaded SDK identity is malformed or selects the historical Hello release")
    repository = Path(values["REPOSITORY"]).resolve(strict=True)
    directory = repository / "io/github/izuloom/korda/mxc" / values["VERSION"]
    files = [directory / ("mxc-" + values["VERSION"] + suffix)
             for suffix in (".pom", ".jar", "-sources.jar", "-javadoc.jar")]
    if any(path.is_symlink() or not path.is_file() or not path.resolve().is_relative_to(repository) for path in files):
        raise ValueError("Downloaded POM/main/source/Javadoc files must be regular files inside the repository")
    before = {path: hashlib.sha256(path.read_bytes()).hexdigest() for path in files}
    if before[files[1]] != values["SHA256"]:
        raise ValueError("Downloaded main JAR differs from the canonical expected digest")
    result = Path(values["RESULT"])
    if result.exists() or result.is_symlink():
        raise ValueError("Readback receipt must be newly written after successful integration")
    for key, path in (("JAR", files[1]), ("POM", files[0])):
        existing = os.environ.get("MXC_CANDIDATE_" + key)
        if existing and Path(existing).resolve(strict=True) != path.resolve():
            raise ValueError("Readback cannot substitute a different candidate " + key)
        os.environ["MXC_CANDIDATE_" + key] = str(path)
    return values, repository, result, before


def independent_candidate(directory, *, attachments=False):
    """Resolve the real product POM in an initially empty, isolated Maven repository."""
    spec = importlib.util.spec_from_file_location("jvm_consumer_support", ROOT / "tests/consumer/java/support.py")
    consumer = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = consumer
    spec.loader.exec_module(consumer)
    workspace = directory / "independent"
    consumer.reset(workspace)
    product = consumer.candidate(consumer.argument_parser(__doc__).parse_args([]), workspace)
    application = workspace / "application"
    repository = workspace / "repository"
    consumer.materialize_project(ROOT / "tests/consumer/java", application, product.version)
    consumer.install(product, application, repository, attachments=attachments)
    classpath = consumer.resolve(application, repository, product)
    installed = [Path(path) for path in classpath.split(os.pathsep) if Path(path).name == product.jar.name]
    if len(installed) != 1 or consumer.digest(installed[0]) != product.sha256:
        raise AssertionError("Independent JVM consumer resolved a different SDK")
    return installed[0], classpath, product


def junit_matrix(directory, jar, classpath, product):
    dependencies = directory / "test-dependencies.txt"
    maven("-f", "modules/mxc/pom.xml", "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
          "-DincludeScope=test", "-Dmdep.outputFile=" + str(dependencies))
    test_dependencies = [item for item in dependencies.read_text().strip().split(os.pathsep)
                         if not Path(item).name.startswith(("jackson-core-", "jspecify-"))]
    testpath = os.pathsep.join([classpath, *test_dependencies])
    compiled = compile_tests(sorted((ROOT / "tests/jvm").glob("*.java")), testpath, directory / "classes")
    with tempfile.TemporaryDirectory(prefix=".korda-jvm-", dir=Path.home()) as cache:
        environment = dict(os.environ, MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_POM=str(product.pom),
                           XDG_CACHE_HOME=cache)
        return subprocess.run([java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-ea",
                               "-Dmxc.root=" + str(ROOT), "-Dmxc.python=" + sys.executable,
                               "-cp", compiled, "acceptance.jvm.JvmSuiteLauncher"], cwd=ROOT, env=environment).returncode


def installed_consumer(directory, classpath, product, digest, *, named):
    source = ROOT / "tests/consumer/java/src/main/java/consumer/RuntimeSmoke.java"
    if named:
        classes = directory / "consumer-module"
        run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "--module-path", classpath,
             "-d", classes, ROOT / "tests/consumer/java/module-info.java", source])
        launcher = ["--enable-native-access=io.github.izuloom.korda.mxc", "--module-path",
                    classpath + os.pathsep + str(classes), "-m", "mxc.consumer/consumer.RuntimeSmoke"]
    else:
        classes = directory / "consumer-classpath"
        compile_tests([source], classpath, classes)
        launcher = ["--enable-native-access=ALL-UNNAMED", "-cp", classpath + os.pathsep + str(classes), "consumer.RuntimeSmoke"]
    run([java_tool("java"), *launcher, product.version, digest])
    return 0


def execute_case(label, operation, *args, **kwargs):
    try:
        java_tool("java")
        java_tool("javac")
    except FileNotFoundError as error:
        print(f"BLOCKED JVM {label}: {error}", file=sys.stderr, flush=True)
        return 2
    try:
        return operation(*args, **kwargs)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"FAILED JVM {label}: {error}", file=sys.stderr, flush=True)
        return 1


def publish_receipt(path, value, *, exclusive=False):
    with tempfile.TemporaryDirectory(dir=path.parent) as temporary:
        staged = Path(temporary) / "receipt.json"
        staged.write_text(json.dumps(value, sort_keys=True, indent=2) + "\n", encoding="utf-8")
        if exclusive:
            os.link(staged, path)
        else:
            staged.replace(path)


def main(argv=()):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--readback", action="store_true",
                        help="Validate the freshly downloaded Maven SDK with independent JVM consumers")
    if parser.parse_args(argv).readback:
        return public_readback()
    directory = ROOT / "target/jvm-integration"
    directory.mkdir(parents=True, exist_ok=True)
    with (directory / "run.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        evidence = directory / "evidence.json"
        public_path = os.environ.get("MXC_CANDIDATE_RESULT")
        if public_path and Path(public_path).resolve() == evidence.resolve():
            raise ValueError("Public readback and local JVM evidence need separate paths")
        evidence.unlink(missing_ok=True)
        return verify(directory, evidence)


def public_readback():
    readback = readback_context(require_backend_scope=False)
    if readback is None:
        raise ValueError("Public readback requires the downloaded-artifact protocol")
    parent = ROOT / "target/jvm-readback"
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="consumer-", dir=parent) as temporary:
        workspace = Path(temporary)
        installed, classpath, product = independent_candidate(workspace, attachments=True)
        for named, label in ((False, "classpath"), (True, "JPMS")):
            result = execute_case(label, installed_consumer, workspace, classpath, product, product.sha256, named=named)
            if result:
                return result
        for path, digest in readback[3].items():
            if hashlib.sha256(installed.with_name(path.name).read_bytes()).hexdigest() != digest:
                raise AssertionError("Installed Maven artifact changed during public readback: " + path.name)
    receipt, value = public_result(readback, product.sha256)
    publish_receipt(receipt, value, exclusive=True)
    return 0


def public_result(readback, digest):
    values, repository, receipt, before = readback
    if before != {path: hashlib.sha256(path.read_bytes()).hexdigest() for path in before}:
        raise AssertionError("Downloaded artifacts changed during independent JVM verification")
    return receipt, {"protocol": 1, "product": "mxc", "version": values["VERSION"],
                     "source_commit": values["SOURCE"], "main_jar_sha256": digest,
                     "repository": str(repository), "integration_verified": True,
                     "executed_modes": ["classpath", "jpms"]}


def verify(directory, evidence):
    subprocess.run([sys.executable, "-m", "unittest", "discover", "-s", "tests/integration/jvm", "-p", "test_*.py", "-v"],
                   cwd=ROOT, check=True)
    scope = backend_scope()
    profile, selected, deferred = scope
    readback = readback_context(scope)
    jar, classpath, product = independent_candidate(directory)
    digest = product.sha256
    matrix = execute_case("matrix", junit_matrix, directory, jar, classpath, product)
    cp = execute_case("classpath", installed_consumer, directory, classpath, product, digest, named=False)
    jpms = execute_case("JPMS", installed_consumer, directory, classpath, product, digest, named=True)
    with jar.open("rb") as installed:
        if hashlib.file_digest(installed, "sha256").hexdigest() != digest:
            raise AssertionError("Installed JVM consumer JAR changed during verification")
    complete = profile == "full" and not deferred and matrix == cp == jpms == 0
    summary = {"jarSha256": digest, "junitBom": "6.1.3",
        "jvmMatrixExit": matrix, "classpathRuntime": cp == 0, "jpmsRuntime": jpms == 0,
        "validationProfile": profile, "selectedBackends": selected, "passedBackends": selected if matrix == 0 else [],
        "deferredBackends": deferred, "completeAcceptance": complete}
    public_receipt = None
    if readback:
        receipt, result = public_result(readback, digest)
        if complete:
            public_receipt = result
    publish_receipt(evidence, summary)
    if public_receipt is not None:
        try:
            publish_receipt(receipt, public_receipt, exclusive=True)
        except OSError:
            evidence.unlink()
            raise
    outcomes = (matrix, cp, jpms)
    if any(code not in (0, 2) for code in outcomes):
        return 1
    missing_required = (profile == "full" and deferred) or (not selected and profile != "hosted-linux-integration")
    return 2 if 2 in outcomes or missing_required else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
