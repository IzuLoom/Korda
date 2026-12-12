#!/usr/bin/env python3
"""Run exact MXC checks or the registered checks selected from actual Git event bounds."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import sys

from checks import ROOT as PRODUCT_ROOT, execute, prerequisites, selected_machine
from plan import commit, emit, plan_checks
from registry import BOOTSTRAP_CHECKS, CHECKS, INTEGRATION_BRANCHES, MACHINES, lanes_for
from products import maven_modules


def github_bounds():
    kind = os.environ["GITHUB_EVENT_NAME"]
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    if kind == "pull_request":
        pr = event["pull_request"]
        base, head, target = pr["base"]["sha"], pr["head"]["sha"], pr["base"]["ref"]
    elif kind == "merge_group":
        group = event["merge_group"]
        base, head = group["base_sha"], group["head_sha"]
        target = group["base_ref"].removeprefix("refs/heads/")
    elif kind == "push":
        base, head = event["before"], event["after"]
        target = event.get("ref", "").removeprefix("refs/heads/")
        if event.get("deleted"):
            raise ValueError("A deleted branch cannot execute product checks")
    elif kind in {"schedule", "workflow_dispatch"}:
        base, head = None, os.environ["GITHUB_SHA"]
        target = os.environ.get("GITHUB_REF", "refs/heads/mxc").removeprefix("refs/heads/")
    else:
        raise ValueError(f"Unsupported CI event: {kind}")
    return kind, base, head, target


def file_digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def freeze_candidate(root, version, directory, *, runtime_set=None):
    """Build once and preserve the exact product bytes for this package job."""
    module = root / "modules/mxc"
    subprocess.run([sys.executable, root / "eng/package/build.py", *(["--runtime-set", runtime_set] if runtime_set else [])],
                   cwd=root, check=True)
    name = f"mxc-{version}"
    for suffix in (".jar", "-sources.jar", "-javadoc.jar"):
        shutil.copyfile(module / "target" / (name + suffix), directory / (name + suffix))
    pom = directory / (name + ".pom")
    shutil.copyfile(module / "pom.xml", pom)
    jar = directory / (name + ".jar")
    digest = file_digest(jar)
    print(f"MXC package candidate {version}, SHA-256 {digest}", flush=True)
    return {"MXC_CANDIDATE_JAR": str(jar), "MXC_CANDIDATE_POM": str(pom),
            "MXC_CANDIDATE_VERSION": version, "MXC_CANDIDATE_SHA256": digest}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--check", action="append", choices=sorted(CHECKS))
    modes.add_argument("--all", action="store_true")
    modes.add_argument("--github-event", action="store_true")
    modes.add_argument("--event", choices=["pull_request", "push", "merge_group"])
    parser.add_argument("--base")
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--target", default="mxc")
    parser.add_argument("--product", choices=["mxc"], help="run all selected checks for this product on this host")
    parser.add_argument("--job", help="run one independently scheduled job from the event plan")
    parser.add_argument("--machine", choices=sorted(MACHINES), help="execute one declared matching-host lane with --check")
    parser.add_argument("--list", action="store_true", help="print the committed change plan without executing it")
    parser.add_argument("--prepare", action="store_true", help="provision pinned build inputs before the normal prerequisite checks")
    parser.add_argument("--install-system", action="store_true", help="allow normal signed distribution package installation with --prepare")
    args = parser.parse_args()
    if not any((args.check, args.all, args.github_event, args.event)):
        parser.error("select --check, --all, --github-event or --event")
    if args.product and not args.github_event:
        parser.error("--product requires --github-event")
    if args.job and (args.product or not (args.github_event or args.event)):
        parser.error("--job requires an event and selects one planned matrix entry")
    if args.machine and not args.check:
        parser.error("--machine requires an explicit --check")
    if args.install_system and not args.prepare:
        parser.error("--install-system requires --prepare")
    host_machine = {"Darwin": "macos-aarch64", "Windows": "windows-x86_64"}.get(platform.system(), "linux")
    revision = args.head
    try:
        if args.check or args.all:
            names = list(dict.fromkeys(args.check or CHECKS))
            lanes = lanes_for(names)
            if args.machine:
                if args.machine != "linux" and any(args.machine not in CHECKS[name]["machines"] for name in names):
                    raise ValueError("The requested machine is not registered for every selected check")
                if args.machine.startswith("linux-"):
                    lanes = [dict(lane, machine=args.machine, runner=MACHINES[args.machine]["runner"])
                             for lane in lanes if lane["machine"] == "linux"]
                else:
                    lanes = [lane for lane in lanes if lane["machine"] == args.machine]
            if args.list:
                print(json.dumps({"checks": names, "lanes": lanes}))
                return 0
            if args.all:
                available = {lane["check"] for lane in lanes if lane["machine"] == host_machine}
                if set(names) != available:
                    print(f"BLOCKED --all: {host_machine} cannot execute {', '.join(sorted(set(names) - available))}",
                          file=sys.stderr)
                    return 2
                execution = [(lane["check"], lane["machine"]) for lane in lanes if lane["machine"] == host_machine]
            else:
                execution = [(name, args.machine or (host_machine if host_machine in CHECKS[name]["machines"]
                                                     and host_machine != "linux" else None)) for name in names]
        else:
            if not args.list:
                caller_root = Path(subprocess.check_output(["git", "rev-parse", "--show-toplevel"], text=True).strip()).resolve()
                if caller_root != PRODUCT_ROOT.resolve():
                    raise ValueError("Event execution must run in the product checkout containing this CI runner")
            if args.github_event:
                event, base, head, target = github_bounds()
                checkout = "HEAD"
            else:
                event, base, head, target = args.event, args.base, args.head, args.target
                checkout = None if args.list else "HEAD"
            result = plan_checks(base, head, event=event, target=target, checkout=checkout)
            emit(result)
            if args.list:
                return 0
            if args.product and not any(job["product"] == args.product for job in result["product_jobs"]):
                raise ValueError("No scheduled checks for the requested product")
            revision = result["head"]
            if args.job:
                job = next((job for job in result["product_jobs"] if job["id"] == args.job), None)
                if job is None:
                    raise ValueError("No scheduled CI job matches " + args.job)
                if job["machine"] != host_machine:
                    raise ValueError("This job requires its registered operating system: " + job["machine"])
                execution = [(name, job["machine"]) for name in job["checks"]]
            else:
                execution = [(lane["check"], lane["machine"]) for lane in result["lanes"] if lane["machine"] == host_machine]
        native_job = host_machine != "linux" and bool(execution)
        runtime_set = host_machine.split("-", 1)[0] if native_job else None
        if native_job:
            for name, machine in execution:
                if machine is not None and machine != host_machine:
                    raise ValueError("Select only matching checks for the " + host_machine + " host")
                if machine is not None:
                    prerequisites(name, machine, verify_tools=False)
        source_schema = bool(args.job or args.check) and {name for name, _ in execution} == {"mxc-schema"}
        named_native_cohort = bool(args.check and len(execution) > 1 and "mxc-native-build" in args.check)
        assembled_job = bool(args.product or args.job or named_native_cohort or
                             (native_job and any(machine == host_machine and name not in BOOTSTRAP_CHECKS
                                                 for name, machine in execution)))
        preparation = {"prepare_inputs": True, "install_system": args.install_system} if args.prepare else {}
        if assembled_job and args.prepare:
            from prepare import prepare
            inputs = {name for name, machine in execution} - BOOTSTRAP_CHECKS
            if inputs:
                # Native-only preparation omits jextract. Every other component
                # shares the full pinned dependency set in this package job.
                profile = "mxc-abi-generator"
                if source_schema or inputs == {"mxc-native-build"}:
                    profile = next(iter(inputs))
                os.environ.update(prepare(check=profile, install_system=args.install_system))
            preparation = {}
        if ((args.product or args.job) and host_machine == "linux"
                and target in INTEGRATION_BRANCHES and event in {"pull_request", "merge_group", "push"}):
            preparation["current_linux"] = True
        if native_job and any(name == "mxc-consumers" for name, _ in execution):
            preparation["separate_consumers"] = True
        assembly_status = 0
        fingerprints = {}
        candidate_variables = ("MXC_CANDIDATE_JAR", "MXC_CANDIDATE_POM", "MXC_CANDIDATE_VERSION", "MXC_CANDIDATE_SHA256")
        independent = BOOTSTRAP_CHECKS | {"mxc-native-build", "mxc-abi-generator", "mxc-schema"}
        with ExitStack() as stack:
            if (preparation.get("current_linux") and args.prepare and args.install_system
                    and any("lxc-unprivileged" in CHECKS[name]["backends"] or name == "mxc-compatibility"
                            for name, _ in execution)):
                # Compatibility runs the registered AOT suite against its installed JAR.
                from prepare import hosted_lxc_profile
                variables, blocker = stack.enter_context(hosted_lxc_profile())
                os.environ.update(variables)
                if blocker:
                    preparation["unprivileged_lxc_blocker"] = blocker
            if (preparation.get("current_linux") and args.github_event and args.prepare and args.install_system
                    and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted"):
                from prepare import hosted_backend_blockers
                requested = {profile for name, _ in execution for profile in CHECKS[name]["backends"]}
                if any(name == "mxc-compatibility" for name, _ in execution):
                    requested.update(CHECKS["mxc-aot"]["backends"])
                preparation["hosted_blockers"] = hosted_backend_blockers(
                    requested, preparation.get("unprivileged_lxc_blocker"))
            needs_candidate = (assembled_job and not source_schema and (PRODUCT_ROOT / "eng/package/build.py").is_file()
                               and any(name not in BOOTSTRAP_CHECKS | {"mxc-native-build", "mxc-abi-generator"}
                                       for name, _ in execution))
            if needs_candidate or source_schema:
                for key in candidate_variables:
                    os.environ.pop(key, None)
            native_checks = []
            native_lane = next((lane for lane in execution if lane[0] == "mxc-native-build"), None)
            if assembled_job and native_lane:
                # The producer validates the staged runtime used by packaging and retains its Rust
                # dependencies alongside the raw library for the ABI layout comparison.
                runtime = selected_machine(*native_lane)
                if os.environ.get("MXC_NATIVE_ROOT"):
                    os.environ["MXC_NATIVE_OUTPUT_ROOT"] = os.environ["MXC_NATIVE_ROOT"]
                status = execute(native_lane[0], machine=native_lane[1], **preparation)
                if status:
                    return status
                execution.remove(native_lane)
                targets = json.loads((PRODUCT_ROOT / "eng/native/pins.json").read_text())["targets"]
                target_dir = Path(os.environ.get("MXC_NATIVE_TARGET_DIR", PRODUCT_ROOT / "target/native-build" / runtime))
                library = {"linux-x86_64": "libmxc_ffi.so", "macos-aarch64": "libmxc_ffi.dylib",
                           "windows-x86_64": "mxc_ffi.dll"}[runtime]
                os.environ["MXC_NATIVE_LIBRARY"] = str(target_dir / targets[runtime] / "release" / library)
                if needs_candidate:
                    # FFM probes read native producer outputs. They can run
                    # while Maven assembles the candidate consumed by the other checks.
                    pool = stack.enter_context(ThreadPoolExecutor(max_workers=2))
                    native_checks = [pool.submit(execute, name, machine=machine, **preparation)
                                     for name, machine in execution if name == "mxc-abi-generator"]
                    execution = [lane for lane in execution if lane[0] != "mxc-abi-generator"]
            if needs_candidate:
                work = PRODUCT_ROOT / "target/ci-candidates"
                work.mkdir(parents=True, exist_ok=True)
                directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="product-", dir=work)))
                version = maven_modules(revision)["mxc"].version
                try:
                    os.environ.update(freeze_candidate(PRODUCT_ROOT, version, directory, runtime_set=runtime_set))
                    fingerprints = {path: file_digest(path) for path in directory.iterdir()}
                except (OSError, subprocess.CalledProcessError) as failure:
                    assembly_status = 2 if isinstance(failure, subprocess.CalledProcessError) and failure.returncode == 2 else 1
                    label = "BLOCKED" if assembly_status == 2 else "FAILED"
                    print(f"{label} MXC candidate assembly: {failure}", file=sys.stderr, flush=True)
            statuses = [assembly_status]
            # These drivers write separate outputs. The other Linux checks share backend
            # state, run nested suites, or need the host to themselves for measurements.
            parallel = {"mxc-schema", "mxc-api", "mxc-consumers"}
            if native_job:
                parallel.update({"mxc-packaging", "mxc-native-build", "mxc-abi-generator"})
            else:
                parallel.update({"mxc-errors", "mxc-platform", "mxc-ownership", "mxc-telemetry"})
            batches = [[lane] for lane in execution]
            if args.job or native_job:
                batch = [lane for lane in execution if lane[0] in parallel]
                batches = [batch] + [[lane] for lane in execution if lane[0] not in parallel]
            for batch in batches:
                runnable = []
                for name, machine in batch:
                    if assembly_status and name not in independent:
                        print(f"BLOCKED {name}: this package job has no verified candidate", file=sys.stderr, flush=True)
                    else:
                        runnable.append((name, machine))
                if len(runnable) > 1:
                    with ThreadPoolExecutor(max_workers=min(2, len(runnable))) as pool:
                        futures = [pool.submit(execute, name, machine=machine, **preparation) for name, machine in runnable]
                        statuses.extend(future.result() for future in futures)
                else:
                    statuses.extend(execute(name, machine=machine, **preparation) for name, machine in runnable)
                if not assembly_status and any(not path.is_file() or file_digest(path) != expected
                                              for path, expected in fingerprints.items()):
                    print("FAILED: the frozen MXC product files changed", file=sys.stderr, flush=True)
                    assembly_status = 1
                    statuses.append(1)
                    for key in candidate_variables:
                        os.environ.pop(key, None)
            statuses.extend(future.result() for future in native_checks)
            return 1 if 1 in statuses else (2 if 2 in statuses else 0)
    except (KeyError, ValueError, RuntimeError, OSError, subprocess.CalledProcessError) as exc:
        print(f"FAILED CI planning: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
