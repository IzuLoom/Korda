"""Shared product-test build and Java tooling, with explicit candidate JAR reuse."""

from __future__ import annotations

import os
import shlex
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from eng.package.candidate_identity import verify_candidate


def run(arguments, *, capture=False):
    print("+ " + shlex.join(map(str, arguments)), flush=True)
    return subprocess.run(list(map(str, arguments)), cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if capture else None).stdout


def java_tool(name):
    home = os.environ.get("JAVA_HOME")
    executable = Path(home) / "bin" / name if home else shutil.which(name)
    if not executable or not Path(executable).is_file():
        raise FileNotFoundError(f"Required Java 25 tool is unavailable: {name}")
    return str(executable)


def maven(*arguments):
    return run([ROOT / "mvnw", "-B", "-ntp", *shlex.split(os.environ.get("MXC_MAVEN_ARGS", "")), *arguments])


def sdk(*, runtime_set=None):
    candidate = os.environ.get("MXC_CANDIDATE_JAR")
    if candidate:
        jar = Path(candidate).resolve(strict=True)
    else:
        selection = ["--runtime-set", runtime_set] if runtime_set is not None else []
        run([sys.executable, ROOT / "eng/package/build.py", *selection])
        candidates = [path for path in (ROOT / "modules/mxc/target").glob("mxc-*.jar")
                      if not path.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar"))]
        if len(candidates) != 1:
            raise RuntimeError(f"Expected exactly one candidate product JAR, found {candidates}")
        jar = candidates[0]
    verify_candidate(jar, sha256=os.environ.get("MXC_CANDIDATE_SHA256"),
                     version=os.environ.get("MXC_CANDIDATE_VERSION"), pom=os.environ.get("MXC_CANDIDATE_POM"))
    target = ROOT / "target"
    target.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="classpath-", dir=target) as work:
        output = Path(work) / "classpath.txt"
        maven("-f", "modules/mxc/pom.xml", "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
              "-DincludeScope=compile", "-Dmdep.outputFile=" + str(output))
        dependencies = output.read_text().strip()
    return jar, os.pathsep.join([str(jar), dependencies])


def compile_tests(sources, classpath, directory):
    directory.mkdir(parents=True, exist_ok=True)
    run([java_tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "-cp", classpath,
         "-d", directory, *sources])
    return os.pathsep.join([str(directory), classpath])


def native_suite(classpath, main_class, output, *, native_access=False):
    run([java_tool("native-image"), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
         *(["--enable-native-access=ALL-UNNAMED"] if native_access else []),
         "-cp", classpath, main_class, output])
    run([output])
