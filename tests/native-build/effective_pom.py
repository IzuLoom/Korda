#!/usr/bin/env python3
"""Check effective-model authority and the Help 3.5.1 prefix regression."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import shlex
import shutil
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "eng/native"))
import source
from eng.build.commands import maven_options

NAMESPACE = "http://maven.apache.org/POM/4.0.0"
GOAL = "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom"


def model(version: str, group: str = "io.github.izuloom.korda", artifact: str = "mxc") -> str:
    return (f'<project xmlns="{NAMESPACE}"><modelVersion>4.0.0</modelVersion>'
            f'<groupId>{group}</groupId><artifactId>{artifact}</artifactId>'
            f'<version>{version}</version></project>')


def controls() -> None:
    def invoke(payload: str | None, failure: bool = False) -> str:
        def maven(arguments, *, cwd):
            if GOAL not in arguments or "-N" not in arguments or cwd != source.ROOT:
                raise AssertionError("Effective model command is not bounded to the product")
            destination = Path(next(value.removeprefix("-Doutput=") for value in arguments
                                    if value.startswith("-Doutput=")))
            if payload is not None:
                destination.write_text(payload)
            if failure:
                raise RuntimeError("Deliberate Maven repository resolution failure")
            return "Incidental Maven warning, unrelated to the product version\n"
        with patch.object(source, "command", side_effect=maven):
            return source.effective_version()

    if invoke(model("0.2.0-candidate+1")) != "0.2.0-candidate+1":
        raise AssertionError("Effective model version was not retained")
    bad = [None, "<broken", model("0-SNAPSHOT", group="wrong.group"),
           model("0-SNAPSHOT", artifact="other"), model("${revision}"), model(""),
           model("0-SNAPSHOT").replace("</project>", "<version>1.0</version></project>"),
           "<projects>" + model("0-SNAPSHOT") + "</projects>"]
    for payload, failure in [(value, False) for value in bad] + [(model("0-SNAPSHOT"), True)]:
        try:
            invoke(payload, failure)
        except RuntimeError:
            continue
        raise AssertionError("Invalid or failed Maven model was accepted")
    print("Effective POM controls passed: exact coordinates, resolved version, fresh output and Maven failure propagation")


def real_maven(cache: Path) -> None:
    """Reproduce the prefix failure with real cached artifacts and no metadata."""
    if not (cache / "org/apache/maven/plugins/maven-help-plugin/3.5.1/maven-help-plugin-3.5.1.jar").is_file():
        raise RuntimeError("The real regression needs the fixed Help plugin in the supplied Maven cache")
    parent = ROOT / "target"
    parent.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="mxc-effective-pom-regression-", dir=parent) as temporary:
        fixture = Path(temporary)
        repository = fixture / "repository"
        # Copy only immutable artifacts and their origin records. No plugin
        # group prefix metadata is provided, and every Maven call is offline.
        for path in cache.rglob("*"):
            if not path.is_file() or not (path.suffix in {".pom", ".jar"} or path.name == "_remote.repositories"):
                continue
            target = repository / path.relative_to(cache)
            target.parent.mkdir(parents=True, exist_ok=True)
            try:
                os.link(path, target)
            except OSError:
                shutil.copyfile(path, target)
        wrapper = "mvnw.cmd" if os.name == "nt" else "mvnw"
        shutil.copy2(ROOT / wrapper, fixture / wrapper)
        shutil.copytree(ROOT / ".mvn", fixture / ".mvn")
        (fixture / "pom.xml").write_text(
            f'<project xmlns="{NAMESPACE}"><modelVersion>4.0.0</modelVersion>'
            '<groupId>io.github.izuloom.korda</groupId><artifactId>native-version-parent</artifactId>'
            '<version>${revision}</version><packaging>pom</packaging>'
            '<properties><revision>0-SNAPSHOT</revision></properties></project>')
        product = fixture / "modules/mxc/pom.xml"
        product.parent.mkdir(parents=True)
        product.write_text(
            f'<project xmlns="{NAMESPACE}"><modelVersion>4.0.0</modelVersion><parent>'
            '<groupId>io.github.izuloom.korda</groupId><artifactId>native-version-parent</artifactId>'
            '<version>${revision}</version><relativePath>../../pom.xml</relativePath></parent>'
            '<artifactId>mxc</artifactId></project>')
        arguments = [*maven_options(), "-o",
                     "-Dmaven.repo.local=" + str(repository), "-Drevision=0.2.0-effective-fixture"]
        try:
            source.command([str(fixture / wrapper), *arguments, "-q", "-f", str(product),
                            "org.apache.maven.plugins:maven-help-plugin:3.5.1:evaluate",
                            "-Dexpression=project.version", "-DforceStdout"], cwd=fixture)
        except RuntimeError as error:
            if "No plugin found for prefix 'help'" not in str(error):
                raise AssertionError("Original evaluator failed for a different reason") from error
        else:
            raise AssertionError("The prefix-metadata regression was not reproduced")
        with patch.object(source, "ROOT", fixture), patch.dict(os.environ, {"MXC_MAVEN_ARGS": shlex.join(arguments)}):
            actual = source.effective_version()
        if actual != "0.2.0-effective-fixture":
            raise AssertionError("Maven inheritance and candidate interpolation were not applied")
        print("Real offline Maven regression passed: evaluate requires missing prefix metadata; effective-pom resolves the inherited stamped version")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--maven-cache", type=Path,
                        help="also run real offline Maven against these already resolved artifacts")
    arguments = parser.parse_args()
    controls()
    if arguments.maven_cache:
        real_maven(arguments.maven_cache.resolve())
