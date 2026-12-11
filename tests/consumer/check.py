#!/usr/bin/env python3
"""Compile every public declaration from independent single-dependency projects."""

from __future__ import annotations

import json
from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE / "java"))
from support import (ROOT, DEPENDENCY_GOAL, argument_parser, candidate, compile_java, install,
                     java_tool, materialize_project, maven, reset, resolve, run, write_evidence)
from declarations import generate
from runtime_host import host_runtime, private_temp_root


def kotlin_command(project, repository, classpath):
    tools = project / "compiler-tools"
    tools.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(HERE / "kotlin/compiler-tools.xml", tools / "pom.xml")
    toolpath = tools / "classpath.txt"
    maven(tools, repository, DEPENDENCY_GOAL, "-Dmdep.outputFile=" + str(toolpath), "-DincludeScope=runtime")
    compiler = toolpath.read_text().strip()
    standard = [part for part in compiler.split(os.pathsep) if Path(part).name.startswith("kotlin-stdlib-")]
    if len(standard) != 1 or "2.5.0" not in standard[0]:
        raise AssertionError("Pinned Kotlin 2.5.0 compiler standard library not resolved")
    home = str(Path(java_tool("java")).parent.parent)
    command = [java_tool("java"), "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
               "-jdk-home", home, "-jvm-target", "25", "-no-stdlib", "-no-reflect",
               "-Xjspecify-annotations=strict", "-classpath", classpath + os.pathsep + standard[0]]
    version = run([*command, "-version"], capture=True)
    if "kotlinc-jvm 2.5.0" not in version:
        raise AssertionError("Unexpected Kotlin compiler version: " + version)
    return command, standard[0]


def negatives(directory, classpath, kotlin):
    cases = [("WrongType.java", r"compiler\.err\.(?:cant\.apply\.symbol|prob\.found\.req).*Containment"),
             ("SealedViolation.java", r"compiler\.err\.[a-z.]*sealed"),
             ("UnsupportedOverload.java", r"compiler\.err\.(?:cant\.apply\.symbols?|prob\.found\.req).*ContainerRequest"),
             ("Classifier.java", r"compiler\.err\.cant\.resolve[.a-z]*.*classifier")]
    count = 0
    for name, pattern in cases:
        result = run([java_tool("javac"), "-XDrawDiagnostics", "--release", "25", "-classpath", classpath,
                      "-d", directory / "negative-java", HERE / "negative" / name], capture=True, check=False)
        if result.returncode == 0 or not re.search(pattern, result.stdout):
            raise AssertionError("Negative fixture failed for an unintended reason: " + name + "\n" + result.stdout)
        count += 1
    for name in ["InternalSpi.java", "InternalFfm.java"]:
        result = run([java_tool("javac"), "-XDrawDiagnostics", "--release", "25", "--module-path", classpath,
                      "-d", directory / ("negative-" + name[:-5]), HERE / "negative/module-info.java",
                      HERE / "negative" / name], capture=True, check=False)
        if result.returncode == 0 or "compiler.misc.not.def.access.not.exported" not in result.stdout:
            raise AssertionError("JPMS encapsulation negative must fail for an actual unexported package: " + result.stdout)
        count += 1
    kotlin_cases = {
        "NullOptions.kt": ("NULL_FOR_NONNULL_TYPE", "ClientOptions"),
        "NullElement.kt": ("ARGUMENT_TYPE_MISMATCH", "EnvironmentEntry"),
        "WrongType.kt": ("ARGUMENT_TYPE_MISMATCH", "Containment"),
    }
    for name, (diagnostic, expected_type) in kotlin_cases.items():
        result = run([*kotlin, "-Xrender-internal-diagnostic-names", "-d", directory / ("negative-" + name[:-3]), HERE / "negative" / name],
                     capture=True, check=False)
        expected_error = f"error: [{diagnostic}]"
        if result.returncode == 0 or not any(expected_error in line and expected_type in line
                                             for line in result.stdout.splitlines()):
            raise AssertionError("Kotlin negative must fail for its nullness/type contract: " + result.stdout)
        count += 1
    return count


def check(arguments):
    # The packaging check composes this same independent consumer. Keep the lock
    # outside its disposable directory so another process cannot remove it.
    target = ROOT / "target"
    target.mkdir(parents=True, exist_ok=True)
    with exclusive(target / "consumer-check.lock"):
        return check_exclusive(arguments)


@contextmanager
def exclusive(path):
    with path.open("a+b") as lock:
        if os.name == "nt":
            import errno
            import msvcrt

            lock.seek(0)
            while True:
                try:
                    msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
                    break
                except OSError as failure:
                    if failure.errno != errno.EDEADLK:
                        raise
        else:
            import fcntl

            fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def check_exclusive(arguments):
    run([sys.executable, HERE / "java/test_candidate_inputs.py", "-v"])
    directory = ROOT / "target/consumer-check"
    reset(directory)
    product = candidate(arguments, directory)
    repository = directory / "repository"
    java = directory / "java-classpath"
    kotlin = directory / "kotlin"
    materialize_project(HERE / "java", java, product.version)
    materialize_project(HERE / "kotlin", kotlin, product.version)
    install(product, java, repository)
    classpath = resolve(java, repository, product)
    kotlin_classpath = resolve(kotlin, repository, product)
    if set(classpath.split(os.pathsep)) != set(kotlin_classpath.split(os.pathsep)):
        raise AssertionError("Stable and Kotlin projects resolved a different product cohort")
    count = generate(java / "src/main/java/consumer/AllPublicJava.java",
                     kotlin / "src/main/kotlin/consumer/AllPublicKotlin.kt")
    maven(java, repository, "compile")
    modular = directory / "java-jpms"
    shutil.copytree(java / "src", modular / "src")
    shutil.copyfile(java / "pom.xml", modular / "pom.xml")
    shutil.copyfile(HERE / "java/module-info.java", modular / "src/main/java/module-info.java")
    maven(modular, repository, "compile")
    compiler, standard = kotlin_command(kotlin, repository, classpath)
    run([*compiler, "-Werror", "-d", kotlin / "target/classes", *sorted((kotlin / "src/main/kotlin").rglob("*.kt"))])
    kotlin_native = None
    if arguments.kotlin_runtime:
        runtime, relative = host_runtime()
        with zipfile.ZipFile(product.jar) as archive, archive.open(f"META-INF/korda-mxc/{runtime}/{relative}") as library:
            library_sha256 = hashlib.file_digest(library, "sha256").hexdigest()
        with tempfile.TemporaryDirectory(dir=private_temp_root(), prefix=".korda-kotlin-") as cache:
            run([java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
                 os.pathsep.join([str(kotlin / "target/classes"), kotlin_classpath, standard]),
                 "consumer.KotlinUsageKt", product.version, runtime, library_sha256],
                env=dict(os.environ, XDG_CACHE_HOME=cache))
        kotlin_native = {"runtimeId": runtime, "librarySha256": library_sha256}
    failures = negatives(directory, classpath, compiler)
    for project, named in [(java, False), (modular, True)]:
        run([java_tool("java"), "-ea",
             *(["--module-path", classpath + os.pathsep + str(project / "target/classes"),
                "-m", "mxc.consumer/consumer.ValueSmoke"] if named else
               ["-cp", classpath + os.pathsep + str(project / "target/classes"), "consumer.ValueSmoke"])])
    sys.path.insert(0, str(HERE / "documentation"))
    from extract import extract, extract_commands, compile_examples
    examples = extract(directory / "documentation")
    extract_commands(directory / "documentation/commands")
    compile_examples(examples, classpath, compiler, directory / "documentation/classes")
    evidence = directory / "consumer.json"
    write_evidence(evidence, product, evidenceLevel="consumer_compiled", publicSymbols=count,
                   javaRelease=25, kotlinCompiler="2.5.0", negativeCases=failures,
                   classpath=classpath, javaClasses=str(java / "target/classes"),
                   moduleClasses=str(modular / "target/classes"), kotlinRuntime=standard,
                   kotlinNativeExecuted=arguments.kotlin_runtime, kotlinLoadedRuntime=kotlin_native,
                   note="Compiled the public API and documentation and executed Java value/nullness assertions.")
    print(f"consumer_compiled: {count} symbols; Java classpath/JPMS, Kotlin 2.5.0, {failures} negatives; "
          f"candidate={product.version} sha256={product.sha256}")
    return evidence


if __name__ == "__main__":
    parser = argument_parser(__doc__)
    parser.add_argument("--kotlin-runtime", action="store_true", help="Load the installed SDK from Kotlin on the matching host")
    check(parser.parse_args())
