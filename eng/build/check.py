#!/usr/bin/env python3
"""Validate the MXC build foundation without compiling an unfinished SDK.

Case IDs are stable acceptance references. All generated fixtures stay under
root target/foundation-jpms; no fixture is installed or used as a product test.
"""
from __future__ import annotations

import argparse
import copy
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

from commands import java_tool, maven_options, maven_wrapper

ROOT = Path(__file__).resolve().parents[2]
PRODUCT = ROOT / "modules/mxc"
FIXTURE = ROOT / "target/foundation-jpms"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
MODULE = "io.github.izuloom.korda.mxc"
EXPORTS = {MODULE, MODULE + ".config", MODULE + ".dev"}
PRODUCTION_DEPENDENCIES = {
    ("tools.jackson.core", "jackson-core", "3.3.0", "compile"),
    ("org.jspecify", "jspecify", "1.0.0", "compile"),
}
PLUGIN_PINS = {
    "maven-toolchains-plugin": "3.3.0",
    "build-helper-maven-plugin": "3.6.1",
    "maven-clean-plugin": "3.5.0",
    "maven-resources-plugin": "3.5.0",
    "maven-compiler-plugin": "3.16.0",
    "maven-surefire-plugin": "3.5.4",
    "maven-failsafe-plugin": "3.5.4",
    "maven-jar-plugin": "3.5.1",
    "maven-source-plugin": "3.4.0",
    "maven-javadoc-plugin": "3.12.0",
    "maven-install-plugin": "3.2.0",
    "maven-deploy-plugin": "3.2.0",
}
SOURCE_ROOTS = {"mxc-ffi", "mxc-schema", "mxc-schema-dev", "runtime"}
HELP = "org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom"
DEPENDENCIES = "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:copy-dependencies"


class GateFailure(Exception):
    pass


class PrerequisiteMissing(GateFailure):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise GateFailure(message)


def passed(case: str, message: str) -> None:
    print(f"PASS {case}: {message}", flush=True)


def text(element: ET.Element, path: str, default: str = "") -> str:
    return element.findtext(path, default, NS).strip()


def run(command: list[str | Path], *, negative: bool = False, environment: dict[str, str] | None = None) -> str:
    process = subprocess.run([str(x) for x in command], cwd=ROOT, text=True,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=environment)
    if negative:
        require(process.returncode != 0, "Expected command rejection, but it succeeded")
    elif process.returncode:
        # Maven's diagnostics distinguish network and toolchain failures from
        # assertions. They are retained instead of silently retrying or skipping.
        print(process.stdout, file=sys.stderr)
        raise GateFailure(f"Command exited {process.returncode}: {command[0]}")
    return process.stdout


def maven(*arguments: str | Path) -> str:
    # Per-invocation settings/cache flags are supplied by the caller. Never
    # persist proxy credentials or host-specific paths in this repository.
    options = maven_options()
    environment = os.environ.copy()
    # The retained wrapper hides wget/curl diagnostics by default. Verbose mode
    # preserves DNS/HTTP/TLS failures without enabling shell tracing (debug).
    environment["MVNW_VERBOSE"] = "true"
    return run([maven_wrapper(ROOT), *options, "--batch-mode", "--no-transfer-progress", *arguments],
               environment=environment)


def toolchain() -> Path:
    system, cpu = platform.system(), platform.machine().lower()
    if (system, cpu) not in {("Linux", "x86_64"), ("Darwin", "arm64"),
                              ("Windows", "amd64"), ("Windows", "x86_64")}:
        raise PrerequisiteMissing("This acceptance lane requires Linux x64, Apple silicon macOS or Windows x64")
    try:
        java, javac, jar, javap = (Path(java_tool(name)).resolve() for name in ("java", "javac", "jar", "javap"))
    except FileNotFoundError as failure:
        raise PrerequisiteMissing(str(failure) + ". Set JAVA_HOME to a full Java 25 JDK.") from failure
    version = run([java, "-version"])
    match = re.search(r'(?:openjdk|java) version "(\d+)', version)
    require(match is not None and int(match.group(1)) == 25,
            "Java 25 is required for MXC foundation; another Java major cannot pass")
    if any(tool.parent != java.parent for tool in (javac, jar, javap)):
        raise PrerequisiteMissing("Java and the selected JDK tools must come from one installation")
    compiler = run([javac, "-version"])
    require(re.search(r"javac 25(?:[.\s]|$)", compiler) is not None,
            "The selected javac is not Java 25")
    if system != "Windows" and not shutil.which("unzip"):
        raise PrerequisiteMissing("unzip is required for the pinned ZIP wrapper checksum")
    print(version.strip(), flush=True)
    print(compiler.strip(), flush=True)
    print(f"Host: {platform.system()} {platform.machine()}, libc {platform.libc_ver()}", flush=True)
    passed("F01", "Java 25 launcher and compiler selected; older/newer majors fail closed")
    return java.parent


def wrapper() -> None:
    properties = dict(line.split("=", 1) for line in
                      (ROOT / ".mvn/wrapper/maven-wrapper.properties").read_text().splitlines()
                      if line and not line.startswith("#"))
    require(properties.get("wrapperVersion") == "3.3.4", "Maven Wrapper pin drift")
    require(properties.get("distributionType") == "only-script", "Unexpected wrapper type")
    require(properties.get("distributionUrl") ==
            "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/3.10.2/"
            "apache-maven-3.10.2-bin.zip", "Unexpected Maven distribution URL")
    require(properties.get("distributionSha256Sum") ==
            "7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df",
            "Maven distribution checksum drift")
    version = maven("--version")
    require(re.search(r"Apache Maven 3\.10\.2(?:\s|\()", version) is not None,
            "The wrapper did not execute Maven 3.10.2")
    require("Java version: 25" in version, "Maven is not running on Java 25")
    # Keep successful cold-download progress out of the acceptance summary;
    # run() retains the complete diagnostics when a command fails.
    print("Apache Maven " + version.split("Apache Maven ", 1)[1].strip(), flush=True)
    passed("F02", "Retained Wrapper 3.3.4 executes checksum-pinned Maven 3.10.2")


def plugins(pom: ET.Element) -> dict[str, ET.Element]:
    entries = pom.findall("m:build/m:plugins/m:plugin", NS)
    names = [text(x, "m:artifactId") for x in entries]
    require(len(names) == len(set(names)), "Duplicate build plugin declarations")
    return dict(zip(names, entries))


def pom_structure() -> ET.Element:
    root = ET.parse(ROOT / "pom.xml").getroot()
    product = ET.parse(PRODUCT / "pom.xml").getroot()
    require(text(root, "m:packaging") == "pom", "Root must remain an aggregate POM")
    require([x.text for x in root.findall("m:modules/m:module", NS)] == ["modules/mxc"],
            "Root must aggregate exactly the sole MXC product")
    require(text(root, "m:properties/m:maven.install.skip") == "true" and
            text(root, "m:properties/m:maven.deploy.skip") == "true",
            "Root aggregator must skip install and deploy")
    require(not root.findall(".//m:execution", NS), "Root must not execute publication/build hooks")
    require(product.find("m:parent", NS) is None, "Product POM must not have a parent")
    require(text(product, "m:groupId") == "io.github.izuloom.korda" and
            text(product, "m:artifactId") == "mxc" and
            text(product, "m:packaging", "jar") == "jar", "Unexpected product identity")
    require(text(root, "m:version") == text(product, "m:version") == "0-SNAPSHOT",
            "Development POMs must retain 0-SNAPSHOT")
    require(text(product, "m:properties/m:maven.compiler.release") == "25", "Compiler release drift")
    require(not product.findall(".//m:mainClass", NS), "The SDK has no Main-Class")
    require("Hello" not in text(product, "m:description"), "Obsolete Hello metadata remains")
    require(not (PRODUCT / "src/main/java/io/github/izuloom/korda/mxc/HelloWorld.java").exists(),
            "Production Hello entrypoint remains")
    require(not (PRODUCT / "src/test/java/io/github/izuloom/korda/mxc/HelloWorldTest.java").exists(),
            "Greeting-only test remains")
    sources = list((PRODUCT / "src/main").rglob("*.java"))
    require(sum(p.name == "module-info.java" for p in sources) == 1, "Exactly one JPMS descriptor required")
    require(all("FoundationPackageAnchor" not in p.read_text() and
                "FoundationHidden" not in p.read_text() for p in sources),
            "Foundation fixtures must never enter production source")
    package_info = PRODUCT / "src/main/java/io/github/izuloom/korda/mxc/package-info.java"
    require("@org.jspecify.annotations.NullMarked" in package_info.read_text(),
            "Public package must declare JSpecify NullMarked")
    deps = product.findall("m:dependencies/m:dependency", NS)
    production = {(text(x, "m:groupId"), text(x, "m:artifactId"), text(x, "m:version"),
                   text(x, "m:scope", "compile")) for x in deps if text(x, "m:scope") != "test"}
    require(production == PRODUCTION_DEPENDENCIES, "Unexpected production dependencies/scopes")
    tests = {(text(x, "m:groupId"), text(x, "m:artifactId")) for x in deps if text(x, "m:scope") == "test"}
    require(tests == {("org.junit.jupiter", "junit-jupiter"),
                      ("org.junit.platform", "junit-platform-launcher")}, "JUnit test dependency drift")
    managed = product.findall("m:dependencyManagement/m:dependencies/m:dependency", NS)
    require(len(managed) == 1 and
            tuple(text(managed[0], "m:" + name) for name in ["groupId", "artifactId", "version", "type", "scope"]) ==
            ("org.junit", "junit-bom", "6.1.3", "pom", "import"), "JUnit BOM pin drift")
    active_plugins = plugins(product)
    require(set(active_plugins) == set(PLUGIN_PINS), "Unexpected default lifecycle plugin set")
    for name, version in PLUGIN_PINS.items():
        require(text(active_plugins[name], "m:version") == version, f"Plugin pin drift: {name}")
    allowed_goals = {"select-jdk-toolchain", "add-source", "integration-test", "verify", "jar-no-fork", "jar"}
    require(all((x.text or "") in allowed_goals for p in active_plugins.values()
                for x in p.findall("m:executions/m:execution/m:goals/m:goal", NS)),
            "Unexpected default lifecycle action")
    toolchains = active_plugins["maven-toolchains-plugin"]
    require(text(toolchains, "m:executions/m:execution/m:configuration/m:version") == "[25,26)",
            "Toolchain must select the Java 25 line")
    generated = active_plugins["build-helper-maven-plugin"].findall(
        "m:executions/m:execution/m:configuration/m:sources/m:source", NS)
    require({x.text for x in generated} ==
            {"${project.build.directory}/generated-sources/" + x for x in SOURCE_ROOTS},
            "Generated ABI/Schema/Dev/runtime roots must be disjoint and complete")
    resources = product.findall("m:build/m:resources/m:resource", NS)
    require(all(text(x, "m:filtering") == "false" for x in resources),
            "All resource copying must preserve exact bytes")
    require(any(text(x, "m:directory") == "${project.build.directory}/generated-resources/runtime"
                for x in resources), "Missing generated runtime resource root")
    exclusions = active_plugins["maven-source-plugin"].findall("m:configuration/m:excludes/m:exclude", NS)
    require({x.text for x in exclusions} >= {"META-INF/korda-mxc/**", "META-INF/native-image/**"},
            "Sources attachment must exclude native/runtime/AOT resources")
    release = product.find("m:profiles/m:profile[m:id='release']", NS)
    require(release is not None and release.find("m:activation", NS) is None,
            "Release profile must remain explicitly activated")
    release_plugins = plugins(release)
    require(text(release_plugins["maven-gpg-plugin"], "m:version") == "3.2.8", "GPG pin drift")
    require(text(release_plugins["central-publishing-maven-plugin"], "m:configuration/m:skipUpload") == "true",
            "Existing bundle profile must keep upload disabled")
    passed("F03", "One parent-free product, unpublished reactor, scoped dependencies and safe default lifecycle")
    passed("F04", "Disjoint generated sources/resources and native-free source attachment inputs")
    return product


def effective_poms() -> Path:
    FIXTURE.mkdir(parents=True, exist_ok=True)
    maven("validate")
    maven("-f", PRODUCT / "pom.xml", "validate")
    # Exercise source-root registration, stopping before missing SDK classes
    # would be compiled. This also resolves the pinned registration plugin.
    generation = maven("-f", PRODUCT / "pom.xml", "generate-sources")
    actual_roots = set(re.findall(r"Source directory: (.+) added\.", generation))
    expected_roots = {str(PRODUCT / "target/generated-sources" / name) for name in SOURCE_ROOTS}
    require(actual_roots == expected_roots, "Actual Maven generated source registration differs")
    maven("-N", HELP, f"-Doutput={FIXTURE / 'root-effective.xml'}")
    maven("-f", PRODUCT / "pom.xml", HELP, f"-Doutput={FIXTURE / 'product-effective.xml'}")
    root = ET.parse(FIXTURE / "root-effective.xml").getroot()
    product = ET.parse(FIXTURE / "product-effective.xml").getroot()
    require(text(root, "m:properties/m:maven.install.skip") == "true" and
            text(root, "m:properties/m:maven.deploy.skip") == "true", "Effective root publication skips lost")
    require(product.find("m:parent", NS) is None, "Effective product has a parent")
    require(text(product, "m:version") == "0-SNAPSHOT", "Effective SDK version differs from development version")
    require(text(product, "m:properties/m:maven.install.skip") != "true" and
            text(product, "m:properties/m:maven.deploy.skip") != "true", "Root publication skips leaked into product")
    production = {(text(x, "m:groupId"), text(x, "m:artifactId"), text(x, "m:version"),
                   text(x, "m:scope", "compile")) for x in product.findall("m:dependencies/m:dependency", NS)
                  if text(x, "m:scope") != "test"}
    require(production == PRODUCTION_DEPENDENCIES, "Effective product production dependencies differ")
    active = plugins(product)
    for name, version in PLUGIN_PINS.items():
        require(name in active and text(active[name], "m:version") == version, f"Effective pin drift: {name}")
    require(not product.findall("m:build//m:mainClass", NS), "Effective manifest config gained Main-Class")
    require("maven-gpg-plugin" not in active and "central-publishing-maven-plugin" not in active,
            "Publication/signing became active in ordinary lifecycle")
    dependencies = FIXTURE / "dependencies"
    dependencies.mkdir()
    maven("-f", PRODUCT / "pom.xml", DEPENDENCIES, "-DincludeScope=compile",
          f"-DoutputDirectory={dependencies}")
    require({x.name for x in dependencies.iterdir()} == {"jackson-core-3.3.0.jar", "jspecify-1.0.0.jar"},
            "Resolved fixture classpath contains unexpected production/test/native dependencies")
    passed("F05", "Real reactor/direct Maven validate and independent effective POM/dependency resolution")
    return dependencies


def descriptor(dependencies: Path, product_pom: ET.Element) -> None:
    source = FIXTURE / "src/main/java"
    source.mkdir(parents=True)
    shutil.copy2(PRODUCT / "src/main/java/module-info.java", source / "module-info.java")
    for package in sorted(EXPORTS):
        directory = source / package.replace(".", "/")
        directory.mkdir(parents=True, exist_ok=True)
        (directory / "package-info.java").write_text(
            f"@org.jspecify.annotations.NullMarked\npackage {package};\n")
    module_path = os.pathsep.join(str(x) for x in sorted(dependencies.glob("*.jar")))
    javac = java_tool("javac")
    empty = run([javac, "-XDrawDiagnostics", "--release", "25", "--module-path", module_path,
                 "-d", FIXTURE / "negative-empty", *sorted(source.rglob("*.java"))], negative=True)
    require("compiler.err.package.empty.or.not.found" in empty, "Empty-export negative failed for the wrong reason")
    passed("F06", "The actual descriptor rejects packages containing only package-info.java")
    for package in sorted(EXPORTS):
        (source / package.replace(".", "/") / "FoundationPackageAnchor.java").write_text(
            f"package {package};\nfinal class FoundationPackageAnchor {{}}\n")
    hidden = source / MODULE.replace(".", "/") / "internal/spi"
    hidden.mkdir(parents=True)
    (hidden / "FoundationHidden.java").write_text(
        f"package {MODULE}.internal.spi;\npublic final class FoundationHidden {{}}\n")
    classes = FIXTURE / "classes"
    run([javac, "--release", "25", "--module-path", module_path,
         "-d", classes, *sorted(source.rglob("*.java"))])
    # Reuse the product's real jar-plugin configuration in an explicitly named,
    # target-only fixture. Calling the jar goal never installs or publishes it.
    fixture_pom = copy.deepcopy(product_pom)
    fixture_pom.find("m:artifactId", NS).text = "foundation-descriptor-fixture"
    build = fixture_pom.find("m:build", NS)
    ET.SubElement(build, "{" + NS["m"] + "}directory").text = str(FIXTURE / "jar")
    ET.SubElement(build, "{" + NS["m"] + "}outputDirectory").text = str(classes)
    ET.register_namespace("", NS["m"])
    ET.ElementTree(fixture_pom).write(FIXTURE / "pom.xml", encoding="utf-8", xml_declaration=True)
    maven("-f", FIXTURE / "pom.xml", "org.apache.maven.plugins:maven-jar-plugin:3.5.1:jar")
    jar = FIXTURE / "jar/foundation-descriptor-fixture-0-SNAPSHOT.jar"
    with zipfile.ZipFile(jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode()
        require(not re.search(r"(?im)^Main-Class:", manifest), "Library jar-plugin configuration added Main-Class")
    description = run([java_tool("jar"), "--describe-module", "--file", jar])
    require(not any(line.startswith(("qualified exports ", "opens ", "qualified opens "))
                    for line in description.splitlines()),
            "Qualified exports and open packages are forbidden")
    require(not description.splitlines()[0].endswith(" open"), "The SDK module must not be open")
    exports = {line.split()[1] for line in description.splitlines() if line.startswith("exports ")}
    requires = {tuple(line.split()[1:]) for line in description.splitlines() if line.startswith("requires ")}
    require(exports == EXPORTS, f"Wrong JPMS exports: {sorted(exports)}")
    require(requires == {("java.base", "mandated"), ("tools.jackson.core",),
                         ("org.jspecify", "static", "transitive")}, f"Wrong JPMS requires: {requires}")
    for package in sorted(EXPORTS):
        info = run([java_tool("javap"), "-p", "-classpath", classes, package + ".FoundationPackageAnchor"])
        require("public final class" not in info and "final class" in info, "Fixture anchor must be package-private")
    consumer = FIXTURE / "consumer/Probe.java"
    consumer.parent.mkdir()
    consumer.write_text(f"import {MODULE}.internal.spi.FoundationHidden;\nclass Probe {{ FoundationHidden hidden; }}\n")
    private = run([javac, "-XDrawDiagnostics", "--release", "25", "--module-path", str(jar) + os.pathsep + module_path,
                   "--add-modules", MODULE, "-d", FIXTURE / "negative-private", consumer], negative=True)
    require("compiler.misc.not.def.access.not.exported" in private, "Private-package consumer failed for the wrong reason")
    passed("F07", "Real descriptor compiles with three exact exports, exact requires and package-private anchors")
    passed("F08", "Unexported internal SPI rejects an external consumer; reused jar configuration has no Main-Class")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--toolchain-only", action="store_true", help="Validate the selected JDK without Maven")
    arguments = parser.parse_args()
    try:
        toolchain()
        if arguments.toolchain_only:
            return 0
        wrapper()
        product_pom = pom_structure()
        if FIXTURE.exists():
            shutil.rmtree(FIXTURE)
        dependencies = effective_poms()
        descriptor(dependencies, product_pom)
        print("MXC foundation accepted: build/descriptor wiring only. Full SDK, JVM/AOT, native, "
              "packaging and independent consumer acceptance require their real component inputs.")
        return 0
    except PrerequisiteMissing as error:
        print(f"BLOCKED mxc-foundation: {error}", file=sys.stderr)
        return 2
    except (GateFailure, OSError, ET.ParseError, zipfile.BadZipFile) as error:
        print(f"FAILED mxc-foundation: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
