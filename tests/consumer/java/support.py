"""Independent installed-artifact consumer support; never compiles SDK sources."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
from eng.build.commands import java_tool, maven_options, maven_wrapper
from eng.package.candidate_identity import verify_candidate

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
GROUP = "io.github.izuloom.korda"
ARTIFACT = "mxc"
MODULE = GROUP + ".mxc"
DEPENDENCY_GOAL = "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath"
HELP_GOAL = "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom"


def run(arguments, *, cwd=None, capture=False, check=True, env=None, timeout=None):
    print("+ " + shlex.join(map(str, arguments)), flush=True)
    result = subprocess.run(list(map(str, arguments)), cwd=cwd or ROOT, env=env,
                            text=True, stdout=subprocess.PIPE if capture else None,
                            stderr=subprocess.STDOUT if capture else None, timeout=timeout)
    if check and result.returncode:
        if result.stdout:
            print(result.stdout, file=sys.stderr, end="")
        result.check_returncode()
    return result.stdout if capture and check else result


def maven(project, repository, *arguments, capture=False):
    return run([maven_wrapper(ROOT), "-B", "-ntp",
                *maven_options(),
                "-Dmaven.repo.local=" + str(repository), "-f", project / "pom.xml", *arguments],
               cwd=project, capture=capture)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def argument_parser(description):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--candidate-jar", default=os.environ.get("MXC_CANDIDATE_JAR"))
    parser.add_argument("--candidate-pom", default=os.environ.get("MXC_CANDIDATE_POM"))
    parser.add_argument("--candidate-version", default=os.environ.get("MXC_CANDIDATE_VERSION"))
    parser.add_argument("--candidate-sha256", default=os.environ.get("MXC_CANDIDATE_SHA256"))
    return parser


@dataclass(frozen=True)
class Candidate:
    jar: Path
    pom: Path
    version: str
    sha256: str


def candidate(arguments, directory):
    directory.mkdir(parents=True, exist_ok=True)
    if arguments.candidate_jar:
        jar = Path(arguments.candidate_jar).resolve(strict=True)
    else:
        run([sys.executable, ROOT / "eng/package/build.py"])
        jars = [path for path in (ROOT / "modules/mxc/target").glob("mxc-*.jar")
                if not path.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar"))]
        if len(jars) != 1:
            raise AssertionError("Expected exactly one product JAR: " + str(jars))
        jar = jars[0].resolve(strict=True)
    sha = verify_candidate(jar, sha256=arguments.candidate_sha256, version=arguments.candidate_version,
                           pom=arguments.candidate_pom)
    if arguments.candidate_pom:
        pom = Path(arguments.candidate_pom).resolve(strict=True)
    else:
        pom = directory / "candidate.pom"
        with zipfile.ZipFile(jar) as archive:
            pom.write_bytes(archive.read("META-INF/maven/" + GROUP + "/mxc/pom.xml"))
    product = ET.parse(pom).getroot()
    if product.find("m:parent", NS) is not None:
        raise AssertionError("Product POM must be independently resolvable without a parent")
    identity = [product.findtext("m:" + key, namespaces=NS) for key in ("groupId", "artifactId", "version")]
    if identity[:2] != [GROUP, ARTIFACT] or not identity[2] or "${" in identity[2]:
        raise AssertionError("Product POM must contain the concrete sole coordinate: " + str(identity))
    if arguments.candidate_version and identity[2] != arguments.candidate_version:
        raise AssertionError("Requested candidate version differs from the product POM")
    for dependency in product.findall(".//m:dependency", NS):
        if dependency.findtext("m:groupId", namespaces=NS) == GROUP:
            raise AssertionError("Product POM must not depend on another Korda product, BOM or native artifact")
    with zipfile.ZipFile(jar) as archive:
        if b"Main-Class:" in archive.read("META-INF/MANIFEST.MF"):
            raise AssertionError("SDK library JAR must not own an application entrypoint")
        audit = json.loads(archive.read("META-INF/korda-mxc/expected-runtimes.json"))
        if audit["sdkVersion"] != identity[2]:
            raise AssertionError("Installed POM and native cohort SDK versions differ")
    return Candidate(jar, pom, identity[2], sha)


def reset(directory):
    if directory.exists():
        shutil.rmtree(directory)
    directory.mkdir(parents=True)


def materialize_project(template, destination, version):
    destination.mkdir(parents=True, exist_ok=True)
    for source in template.rglob("*"):
        if source.is_file() and (source.name == "pom.xml" or "src" in source.relative_to(template).parts):
            target = destination / source.relative_to(template)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(source.read_bytes().replace(b"@MXC_VERSION@", version.encode("utf-8")))
    assert_single_dependency(destination / "pom.xml", version)


def assert_single_dependency(pom, version):
    project = ET.parse(pom).getroot()
    if project.find("m:parent", NS) is not None:
        raise AssertionError("Consumer must not inherit the product reactor")
    dependencies = project.findall("m:dependencies/m:dependency", NS)
    if len(dependencies) != 1:
        raise AssertionError("Independent SDK consumer declares exactly one dependency")
    dependency = dependencies[0]
    identity = [dependency.findtext("m:" + key, namespaces=NS) for key in ("groupId", "artifactId", "version")]
    if identity != [GROUP, ARTIFACT, version]:
        raise AssertionError("Unexpected consumer dependency: " + str(identity))
    if dependency.find("m:classifier", NS) is not None or project.find("m:dependencyManagement", NS) is not None:
        raise AssertionError("Consumer must not choose a native classifier or product BOM")


def installed_jar(repository, candidate):
    return repository / "io/github/izuloom/korda/mxc" / candidate.version / ("mxc-" + candidate.version + ".jar")


def install(candidate, project, repository, *, attachments=False):
    if any(repository.glob("io/github/izuloom/korda/**")):
        raise AssertionError("Isolated product repository was not initially empty")
    classifiers = {}
    if attachments:
        classifiers = {name: candidate.jar.with_name(candidate.jar.stem + "-" + name + ".jar")
                       for name in ("sources", "javadoc")}
        for path in classifiers.values():
            if not path.is_file():
                raise FileNotFoundError(path)
    maven(project, repository, "org.apache.maven.plugins:maven-install-plugin:3.2.0:install-file",
          "-Dfile=" + str(candidate.jar), "-DpomFile=" + str(candidate.pom), "-DgeneratePom=false",
          *(f"-D{name}={path}" for name, path in classifiers.items()))
    installed = installed_jar(repository, candidate)
    if digest(installed) != candidate.sha256 or digest(installed.with_suffix(".pom")) != digest(candidate.pom):
        raise AssertionError("Installed product JAR or POM bytes changed")
    for name, path in classifiers.items():
        local = installed.with_name(installed.stem + "-" + name + ".jar")
        if digest(local) != digest(path):
            raise AssertionError("Installed attachment bytes changed: " + name)


def resolve(project, repository, candidate):
    output = project / "dependency-classpath.txt"
    maven(project, repository, DEPENDENCY_GOAL, "-Dmdep.outputFile=" + str(output), "-DincludeScope=compile")
    paths = [Path(path) for path in output.read_text().strip().split(os.pathsep)]
    products = [path for path in paths if path.is_relative_to(repository / "io/github/izuloom/korda")]
    if products != [installed_jar(repository, candidate)] or digest(products[0]) != candidate.sha256:
        raise AssertionError("Consumer resolved a different or multiple Korda artifacts")
    if any("korda-reactor" in str(path) or not path.is_relative_to(repository) for path in paths):
        raise AssertionError("Consumer resolved outside its isolated repository")
    return os.pathsep.join(map(str, paths))


def compile_java(sources, classpath, destination, *, modular=False):
    destination.mkdir(parents=True, exist_ok=True)
    run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror",
         "--module-path" if modular else "-classpath", classpath, "-d", destination, *sources])


def kotlin_command(project, repository, classpath):
    tools = project / "compiler-tools"
    tools.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ROOT / "tests/consumer/kotlin/compiler-tools.xml", tools / "pom.xml")
    toolpath = tools / "classpath.txt"
    maven(tools, repository, DEPENDENCY_GOAL, "-Dmdep.outputFile=" + str(toolpath), "-DincludeScope=runtime")
    compiler = toolpath.read_text().strip()
    standard = [part for part in compiler.split(os.pathsep) if Path(part).name.startswith("kotlin-stdlib-")]
    if len(standard) != 1 or Path(standard[0]).name != "kotlin-stdlib-2.5.0.jar":
        raise AssertionError("Pinned Kotlin 2.5.0 compiler standard library not resolved")
    home = str(Path(java_tool("java")).parent.parent)
    command = [java_tool("java"), "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
               "-jdk-home", home, "-jvm-target", "25", "-no-stdlib", "-no-reflect",
               "-Xjspecify-annotations=strict", "-classpath", classpath + os.pathsep + standard[0]]
    version = run([*command, "-version"], capture=True)
    if "kotlinc-jvm 2.5.0" not in version:
        raise AssertionError("Unexpected Kotlin compiler version: " + version)
    return command, standard[0]


def compile_kotlin(project, compiler):
    classes = project / "target/classes"
    sources = sorted((project / "src/main/kotlin").rglob("*.kt"))
    run([*compiler, "-Werror", "-d", classes, *sources])
    return classes


def write_evidence(path, candidate, **values):
    path.write_text(json.dumps({"candidateVersion": candidate.version, "candidateSha256": candidate.sha256,
                                "candidateJar": str(candidate.jar), **values}, indent=2) + "\n")
