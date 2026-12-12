#!/usr/bin/env python3
"""Verify source/cohort compatibility and the explicitly breaking Hello migration."""

from __future__ import annotations

import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile
import nested_check

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/consumer/java"))
from support import (argument_parser, candidate, compile_java, digest, install, java_tool,
                     materialize_project, maven, reset, resolve, run, write_evidence)
sys.path.insert(0, str(ROOT / "eng/compatibility"))
from baseline import (ABI_IDENTITY, SCHEMA_IDENTITY, UPSTREAM, canonical, compare_sources,
                      read_json, schema_fingerprint, sha256)


sys.path.insert(0, str(ROOT / "eng/native"))
from elf import MACHINES
from macho import arm64_dylib
from pe import amd64_dll
from runtimes import MACOS, RUNTIME_SETS, WINDOWS, library_name


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    value = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(value)
    return value


def tree_bytes(directory):
    return {str(path.relative_to(directory)): path.read_bytes() for path in directory.rglob("*") if path.is_file()}


def public_catalog(baseline, product, classpath, directory):
    packages = {"io.github.izuloom.korda.mxc", "io.github.izuloom.korda.mxc.config", "io.github.izuloom.korda.mxc.dev"}
    names = [row["owner"] for row in baseline["symbols"] if row["kind"] == "type"]
    def binary(name):
        package = next(value for value in sorted(packages, key=len, reverse=True) if name.startswith(value + "."))
        return package + "." + name[len(package) + 1:].replace(".", "$")
    inventory = directory / "public-classes.txt"
    inventory.write_text("\n".join(map(binary, names)) + "\n")
    classes = directory / "api-classes"
    compile_java([ROOT / "tests/api/ApiProbe.java", ROOT / "tests/api/ApiBehavior.java"], classpath, classes)
    actual = run([java_tool("java"), "-cp", os.pathsep.join([str(classes), classpath]), "ApiProbe", inventory], capture=True)
    signatures = module("signatures", ROOT / "tests/api/signatures.py")
    rows = signatures.compiled_rows(baseline, actual)
    expected = set(baseline["compiledRows"])
    if expected != signatures.expected_rows(baseline):
        raise AssertionError("Compiled-row snapshot diverges from the reviewed declaration baseline")
    if rows != expected:
        raise AssertionError("Compiled API signature/record/sealed/constant baseline changed: "
                             + str(rows ^ expected))
    with zipfile.ZipFile(product.jar) as archive:
        public_files = {name[:-6].replace("/", ".").replace("$", ".") for name in archive.namelist()
                        if name.endswith(".class") and not name.endswith("package-info.class")
                        and name.rsplit("/", 1)[0].replace("/", ".") in packages}
    if public_files != set(names):
        raise AssertionError("Unexpected extra or removed public-package type")
    run([java_tool("java"), "-ea", "-cp", os.pathsep.join([str(classes), classpath]), "ApiBehavior"])


def inspect_artifact(product, classpath, directory, runtime_set):
    with zipfile.ZipFile(product.jar) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise AssertionError("Duplicate SDK ZIP entry")
        audit = read_json(archive.read("META-INF/korda-mxc/expected-runtimes.json"))
        if (audit["sdkVersion"], audit["nativeVersion"], audit["upstreamCommit"], audit["abiManifestSha256"]) != (
                product.version, "1.1.0", UPSTREAM, ABI_IDENTITY):
            raise AssertionError("Packaged native cohort differs from the exact reviewed product")
        if set(audit["runtimes"]) != set(RUNTIME_SETS[runtime_set]):
            raise AssertionError("Native runtime inventory differs from the requested cohort: " + runtime_set)
        expected = {key: audit[key] for key in ("sdkVersion", "nativeVersion", "upstreamCommit", "abiManifestSha256")}
        expected["schemaSha256"] = SCHEMA_IDENTITY
        for runtime in RUNTIME_SETS[runtime_set]:
            prefix = "META-INF/korda-mxc/" + runtime + "/"
            raw = archive.read(prefix + "runtime.json")
            value = read_json(raw)
            expected[runtime] = sha256(raw)
            if audit["runtimes"][runtime]["manifestSha256"] != sha256(raw):
                raise AssertionError("Manifest's original-byte digest differs from its trust audit")
            if (value["runtimeId"], value["sdkVersion"], value["nativeFeatures"], value["abiManifestSha256"]) != (
                    runtime, product.version, [], ABI_IDENTITY):
                raise AssertionError("Embedded runtime version/features/ABI pairing changed")
            paths = {entry["path"] for entry in value["files"]}
            packaged = {name[len(prefix):] for name in names if name.startswith(prefix) and not name.endswith("/")}
            if packaged != paths | {"runtime.json"}:
                raise AssertionError("Runtime files and declared inventory differ")
            for entry in value["files"]:
                if sha256(archive.read(prefix + entry["path"])) != entry["sha256"]:
                    raise AssertionError("Native file bytes differ from manifest")
            library = archive.read(prefix + "native/" + library_name(runtime))
            if runtime == MACOS:
                if not arm64_dylib(library):
                    raise AssertionError("Embedded macOS runtime must be an arm64 Mach-O dylib")
            elif runtime == WINDOWS:
                if not amd64_dll(library):
                    raise AssertionError("Embedded Windows runtime must be an AMD64 PE32+ DLL")
            elif library[:6] != b"\x7fELF\x02\x01" or int.from_bytes(library[18:20], "little") != MACHINES[runtime]:
                raise AssertionError("Embedded native ELF class/byte order/CPU mismatch")
        metadata = read_json(archive.read("META-INF/native-image/io.github.izuloom.korda/mxc/reachability-metadata.json"))
        actual_resources = {(entry.get("module"), entry["glob"]) for entry in metadata["resources"]}
        paths = {name for name in names if not name.endswith("/") and (
            name.startswith("META-INF/korda-mxc/") or name.startswith("META-INF/licenses/")
            or name in {"META-INF/LICENSE", "META-INF/NOTICE"})}
        expected_resources = {(module_name, path) for path in paths for module_name in (None, "io.github.izuloom.korda.mxc")}
        if actual_resources != expected_resources or len(actual_resources) != len(metadata["resources"]):
            raise AssertionError("AOT resources must have exactly paired classpath and named-module registration")
        properties = archive.read("META-INF/native-image/io.github.izuloom.korda/mxc/native-image.properties")
        if b"--enable-native-access" in properties or b"EnableFallbackCompilation" in properties:
            raise AssertionError("SDK must not embed a mode-specific permission or compiler workaround")
        expanded = directory / "expanded"
        for name in names:
            if name.endswith("/"):
                continue
            if Path(name).is_absolute() or ".." in Path(name).parts:
                raise AssertionError("Unsafe archive path")
            target = expanded / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(archive.read(name))
    classes = directory / "cohort-classes"
    compile_java([ROOT / "tests/compatibility/CohortProbe.java"], classpath, classes)
    output = run([java_tool("java"), "-cp", os.pathsep.join([str(classes), classpath]),
                  "io.github.izuloom.korda.mxc.internal.loading.CohortProbe"], capture=True)
    compiled = dict(line.split("=", 1) for line in output.splitlines() if "=" in line)
    if compiled != expected:
        raise AssertionError("Compiled trust values disagree with the candidate's native/schema cohort")
    return expanded, metadata


def deterministic(upstream, product, expanded, directory, metadata, runtime_set):
    schema = module("compat_schema_generator", ROOT / "eng/generate/schema/generate.py")
    for number in (1, 2):
        schema.generate(upstream, directory / f"schema-{number}")
    if tree_bytes(directory / "schema-1") != tree_bytes(directory / "schema-2"):
        raise AssertionError("Schema regeneration is not byte deterministic")
    binding = module("compat_abi_generator", ROOT / "eng/generate/abi/generate.py")
    abi = read_json((ROOT / "eng/native/native-abi.json").read_bytes())
    descriptors = binding.descriptors(abi)
    descriptors["abiManifestSha256"] = ABI_IDENTITY
    inventory = directory / "descriptors.json"
    inventory.write_text(json.dumps(descriptors, sort_keys=True) + "\n")
    aot = module("compat_aot_generator", ROOT / "eng/generate/native-image/generate.py")
    for number in (1, 2):
        aot.generate(inventory, expanded, directory / "absent-resources", directory / f"aot-{number}")
    if tree_bytes(directory / "aot-1") != tree_bytes(directory / "aot-2"):
        raise AssertionError("AOT metadata regeneration is not byte deterministic")
    if read_json((directory / "aot-1/reachability-metadata.json").read_bytes()) != metadata:
        raise AssertionError("Packaged AOT descriptors/options/callback/resources are stale")
    runtime = module("compat_runtime_generator", ROOT / "eng/generate/runtime/generate.py")
    native = expanded / "META-INF/korda-mxc"
    for number in (1, 2):
        runtime.generate(native, directory / f"runtime-{number}", ROOT / "eng/native/native-abi.json", product.version, upstream, runtime_set)
    if tree_bytes(directory / "runtime-1") != tree_bytes(directory / "runtime-2"):
        raise AssertionError("Runtime trust generation is not byte deterministic")


MISSING_HELLO = ("compiler.err.cant.resolve.location: kindname.class, HelloWorld, , , "
                 "(compiler.misc.location: kindname.package, io.github.izuloom.korda.mxc, null)")
MISSING_CLASSIFIER = ("compiler.err.cant.resolve.location.args: kindname.method, classifier, , , "
                      "(compiler.misc.location.1: kindname.variable, info, io.github.izuloom.korda.mxc.RuntimeInfo)")


def require_missing_symbol(source, classpath, target, diagnostic):
    result = run([java_tool("javac"), "-XDrawDiagnostics", "--release", "25", "-classpath", classpath,
                  "-d", target, source], capture=True, check=False)
    if result.returncode != 1 or not any(line.endswith(diagnostic) for line in result.stdout.splitlines()):
        raise AssertionError("Migration negative failed for an unintended reason: " + result.stdout)


def migration(product, classpath, directory, repository):
    old = directory / "hello-consumer"
    materialize_project(ROOT / "tests/consumer/java", old, "0.1.0")
    # This independent project intentionally uses only the old published entrypoint.
    shutil.rmtree(old / "src")
    source = old / "src/main/java/migration/HelloConsumer.java"
    source.parent.mkdir(parents=True)
    shutil.copyfile(ROOT / "tests/compatibility/HelloConsumer.java", source)
    maven(old, repository, "compile")
    release = repository / "io/github/izuloom/korda/mxc/0.1.0"
    old_jar, old_pom = release / "mxc-0.1.0.jar", release / "mxc-0.1.0.pom"
    if digest(old_jar) != "1c83aa274059d5c5a279c2da51de174a9475794d4a5691c8aae7c2e9cfaafeba":
        raise AssertionError("Immutable published Hello JAR bytes differ from reviewed release")
    if digest(old_pom) != "0bd9bd7728c3a757867e0e90100fcf97bd49e79ecbf5cd312d64475a2a9bb212":
        raise AssertionError("Immutable published Hello POM bytes differ from reviewed release")
    output = run([java_tool("java"), "-cp", os.pathsep.join([str(old / "target/classes"), str(old_jar)]),
                  "migration.HelloConsumer"], capture=True)
    if output.strip() != "Hello, World!":
        raise AssertionError("Old consumer output changed")
    require_missing_symbol(source, classpath, directory / "negative", MISSING_HELLO)
    require_missing_symbol(ROOT / "tests/consumer/negative/Classifier.java", classpath,
                           directory / "negative", MISSING_CLASSIFIER)
    smoke = ROOT / "tests/consumer/java/src/main/java/consumer/RuntimeSmoke.java"
    compile_java([smoke], classpath, directory / "current-classes")
    return [java_tool("java"), "--enable-native-access=ALL-UNNAMED", "-cp",
            os.pathsep.join([str(directory / "current-classes"), classpath]), "consumer.RuntimeSmoke",
            product.version, product.sha256]


def publish_evidence(directory, product, status, **values):
    if status == 0:
        nested_check.verify_candidate(product.jar, sha256=product.sha256, version=product.version, pom=product.pom)
    with tempfile.TemporaryDirectory(dir=directory) as temporary:
        staged = Path(temporary) / "compatibility.json"
        write_evidence(staged, product, **values)
        staged.replace(directory / staged.name)


def main():
    parser = argument_parser(__doc__)
    parser.add_argument("--runtime-set", choices=RUNTIME_SETS, default="linux")
    parser.add_argument("--axes-only", action="store_true",
                        help="Record compatibility-axis evidence without claiming package/AOT acceptance")
    directory = ROOT / "target/compatibility-check"
    directory.parent.mkdir(parents=True, exist_ok=True)
    with (directory.parent / "compatibility-check.lock").open("a") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            args = parser.parse_args()
            if os.name == "nt" and (not args.axes_only or args.runtime_set not in {"windows", "all"}):
                parser.error("Windows compatibility requires --axes-only with --runtime-set windows or all")
        except SystemExit as exit_status:
            if exit_status.code:
                (directory / "compatibility.json").unlink(missing_ok=True)
            raise
        reset(directory)
        return verify(directory, args)


def verify(directory, args):
    product = candidate(args, directory)
    baseline = compare_sources()
    upstream_value = os.environ.get("MXC_UPSTREAM_SOURCE", os.environ.get("MXC_SOURCE_DIR"))
    if not upstream_value:
        raise RuntimeError("Set MXC_UPSTREAM_SOURCE to the exact verified source checkout")
    upstream = Path(upstream_value).resolve(strict=True)
    schema_fingerprint(upstream, baseline)
    run([sys.executable, "-m", "unittest", "discover", "-s", "tests/compatibility", "-p", "test_*.py", "-v"])
    project = directory / "current-consumer"
    materialize_project(ROOT / "tests/consumer/java", project, product.version)
    repository = directory / "repository"
    install(product, project, repository)
    classpath = resolve(project, repository, product)
    public_catalog(baseline, product, classpath, directory)
    expanded, metadata = inspect_artifact(product, classpath, directory, args.runtime_set)
    deterministic(upstream, product, expanded, directory, metadata, args.runtime_set)
    runtime_smoke = migration(product, classpath, directory, repository)
    os.environ.update(MXC_CANDIDATE_JAR=str(product.jar), MXC_CANDIDATE_POM=str(product.pom),
                      MXC_CANDIDATE_VERSION=product.version, MXC_CANDIDATE_SHA256=product.sha256)
    profile = os.environ.get("MXC_CI_VALIDATION_PROFILE", "full")
    if profile not in nested_check.PROFILES:
        raise ValueError("Unknown compatibility validation profile: " + profile)
    try:
        runtime_exit = run(runtime_smoke, check=False, timeout=60).returncode
    except subprocess.TimeoutExpired as error:
        print(f"FAILED packaged runtime: {error}", file=sys.stderr, flush=True)
        runtime_exit = 1
    results = {"packaged-runtime": runtime_exit}
    # Compare the compiled candidate's wire behavior with the independent
    # schema oracle as well as fingerprinting the generator and its inputs.
    results["compiled-schema-jvm"] = run([sys.executable, ROOT / "tests/schema/check.py", "--jvm-only"],
                                         check=False).returncode
    observed = {}
    if not args.axes_only:
        for check in nested_check.DEPENDENCIES:
            try:
                results[check], observed[check] = nested_check.run_nested(check)
            except (OSError, RuntimeError, ValueError, KeyError, zipfile.BadZipFile) as error:
                print(f"FAILED {check} compatibility observation: {error}", file=sys.stderr, flush=True)
                results[check] = 1
                observed[check] = {"observationError": str(error)}
    status, level, complete = nested_check.verdict(profile, args.axes_only, results, observed)
    publish_evidence(directory, product, status,
                   evidenceLevel=level, validationProfile=profile,
                   hostedPrerequisites=json.loads(os.environ["MXC_CI_HOSTED_BACKEND_BLOCKERS"])
                   if profile == "hosted-linux-integration" else {},
                   sourceRows=2212, publicSymbols=763, helloMigration="intentional_breaking_0.x",
                   checks=results, nestedDriverObservations=observed, completeAcceptance=complete)
    print("Compatibility " + level + " for " + product.sha256)
    return status


if __name__ == "__main__":
    raise SystemExit(main())
