#!/usr/bin/env python3
"""Build extracted instructions and run their real JVM and Native Image examples."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
from eng.build.commands import maven_options

sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import (NS, argument_parser, candidate, install, java_tool, maven, reset,
                     resolve, run, write_evidence)
sys.path.insert(0, str(ROOT / "tests/consumer"))
from check import kotlin_command
from extract import extract, extract_commands, compile_examples


def deferred_example(example, named, profiles, reasons):
    if profiles is None or example.gate not in {"backend", "pty"} or "bubblewrap" in profiles:
        return None
    reason = reasons.get("bubblewrap")
    if not reason:
        raise ValueError("Missing hosted prerequisite observation for the documented Bubblewrap example")
    return {"example": example.source.name, "mode": "JPMS" if named else "classpath",
            "backend": "bubblewrap", "status": "not_run", "reason": reason}


def main():
    parser = argument_parser(__doc__)
    parser.add_argument("--compile-only", action="store_true",
                        help="Explicit compile evidence only; does not satisfy the documentation runtime gate")
    arguments = parser.parse_args()
    directory = ROOT / "target/documentation-check"
    reset(directory)
    product = candidate(arguments, directory)
    examples = extract(directory / "sources")
    recipes = extract_commands(directory / "commands")
    project = directory / "application"
    project.mkdir()
    pom_source = next(example.source for example in examples if example.gate == "project")
    pom = ET.parse(pom_source)
    version = pom.getroot().find("m:properties/m:mxc.version", NS)
    if version is None or version.text != "0.2.0":
        raise AssertionError("Document the proposed complete SDK version explicitly")
    version.text = product.version
    ET.register_namespace("", NS["m"])
    pom.write(project / "pom.xml", encoding="utf-8", xml_declaration=True)
    sources = project / "src/main/java/docs"
    sources.mkdir(parents=True)
    for example in examples:
        if example.language == "java" and example.gate != "module":
            shutil.copyfile(example.source, sources / example.source.name)
    repository = directory / "repository"
    install(product, project, repository)
    classpath = resolve(project, repository, product)
    maven(project, repository, "compile")
    compiler, standard = kotlin_command(project, repository, classpath)
    classes = compile_examples(examples, classpath, compiler, directory / "classes")
    if arguments.compile_only:
        write_evidence(directory / "documentation.json", product, evidenceLevel="consumer_compiled",
                       completeAcceptance=False, examples=len(examples))
        print("consumer_compiled: all extracted documentation; runtime/backend/AOT gates remain unrun")
        return
    failures, deferred = [], []
    hosted = os.environ.get("MXC_CI_VALIDATION_PROFILE") == "hosted-linux-integration"
    profiles = json.loads(os.environ["MXC_CI_BACKEND_PROFILES"]) if hosted else None
    reasons = json.loads(os.environ["MXC_CI_DEFERRED_PROFILES"]) if hosted else {}
    execution_order = {"pure": 0, "runtime": 1, "backend": 2, "pty": 3}
    for example in sorted(examples, key=lambda entry: execution_order.get(entry.gate, -1)):
        if example.gate in {"project", "module", "support"}:
            continue
        if example.language == "kotlin":
            run([java_tool("java"), "-cp", os.pathsep.join([str(classes / "kotlin"), classpath, standard]), example.main], timeout=60)
            continue
        for named in [False, True]:
            case = deferred_example(example, named, profiles, reasons)
            if case:
                deferred.append(case)
                print(json.dumps(case, sort_keys=True), flush=True)
                continue
            permission = "io.github.izuloom.korda.mxc" if named else "ALL-UNNAMED"
            command = [java_tool("java"), "--enable-native-access=" + permission]
            command += (["--module-path", os.pathsep.join([str(classes / "jpms"), classpath]), "-m", "example.mxc/" + example.main]
                        if named else ["-cp", os.pathsep.join([str(classes / "classpath"), classpath]), example.main])
            try:
                run(command, timeout=60)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as failure:
                failures.append({"example": example.source.name, "mode": "JPMS" if named else "classpath",
                                 "gate": example.gate, "error": str(failure)})
    # Execute the literal extracted recipes. The shim chooses the verified Maven
    # distribution and isolated local cache; it adds no consumer dependency or
    # native metadata. No source-copy translation can conceal a broken command.
    tools = directory / "tools"
    tools.mkdir()
    launcher = tools / "mvn"
    launcher.write_text("#!/bin/sh\nexec " + shlex.join([str(ROOT / "mvnw"), "-B", "-ntp",
                         *maven_options(),
                         "-Dmaven.repo.local=" + str(repository)]) + ' "$@"\n')
    launcher.chmod(0o700)
    environment = dict(os.environ, MXC_VERSION=product.version,
                       PATH=str(tools) + os.pathsep + os.environ.get("PATH", ""))
    for recipe in ["classpath", "native-maven", "jpms", "native-jpms"]:
        if recipe == "jpms":
            shutil.copyfile(next(example.source for example in examples if example.gate == "module"),
                            project / "src/main/java/module-info.java")
        try:
            run(["bash", recipes[recipe]], cwd=project, env=environment)
        except subprocess.CalledProcessError as failure:
            failures.append({"recipe": recipe, "error": str(failure)})
    if failures:
        write_evidence(directory / "documentation.json", product, evidenceLevel="mechanism_verified",
                       completeAcceptance=False, examples=len(examples), failures=failures, deferred=deferred,
                       completed="compiled all examples; all JVM and AOT recipes attempted")
        raise RuntimeError("Documentation execution gates remain incomplete: " + str(failures))
    write_evidence(directory / "documentation.json", product,
                   evidenceLevel="hosted_runnable_cases_executed" if deferred else "product_verified",
                   completeAcceptance=not deferred, deferred=deferred, examples=len(examples),
                   modes=["classpath", "JPMS", "Native Image"])
    print(f"Documentation tested installed candidate {product.sha256}; deferred hosted cases: {len(deferred)}")


if __name__ == "__main__":
    main()
