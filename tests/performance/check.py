#!/usr/bin/env python3
"""C07 performance gates over the real main JAR and the same native backend policy."""
import argparse
from contextlib import ExitStack, contextmanager
from dataclasses import dataclass, replace
import fcntl
import hashlib
import importlib.util
import json
import os
import re
import resource
import shlex
import shutil
import stat
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

from guest import private_guest
from resources import compare_baseline, conditions, run_sampled, summary

ROOT = Path(__file__).resolve().parents[2]
PARITY = ROOT / "tests/integration/parity"
sys.path.insert(0, str(PARITY))
import support

MAIN = "acceptance.performance.PerformanceProbe"
MIB = 1024 * 1024


@dataclass(frozen=True)
class Case:
    name: str
    kind: str
    size: int = 0
    stream: str = "stdout"
    width: int = 1
    warmups: int = 10
    iterations: int = 30
    terminal_wire: tuple[int, str] | None = None

    def native(self):
        return {"input": self.size if self.kind in ("duplex", "ping", "ping-buffered", "buffered-control") else 0,
                "stdout": self.size if self.stream != "stderr" else 0,
                "stderr": self.size if self.stream in ("stderr", "both") else 0,
                "roundTripBytes": 4096 if self.kind in ("ping", "ping-buffered") else 0,
                "ioIdleTimeout": 60, "firstReplyTimeout": 5 if self.kind == "ping-buffered" else None,
                "pty": self.kind.startswith("pty"), "delay": 1500 if self.kind == "pty-stalled" else 0,
                "cohort": self.name.startswith("concurrent/"), "width": self.width, "warmups": self.warmups, "iterations": self.iterations, "terminalWire": self.terminal_wire}


def workloads(pipe_capacity):
    result = [Case("startup/empty", "empty", iterations=50), Case("startup/4KiB", "emit", 4096, iterations=50)]
    for size in (MIB, 64 * MIB):
        for stream in ("stdout", "stderr", "both"):
            result.append(Case(f"binary/{size}/{stream}", "emit", size, stream))
    result += [Case("interactive/ping", "ping", 65536), Case("interactive/duplex", "duplex", 16 * MIB, "both"),
               Case("pty/short-delayed", "pty-stalled", max(131072, 2 * pipe_capacity)),
               Case("pty/large-delayed", "pty-stalled", max(MIB, 4 * pipe_capacity))]
    for width in (1, 8, 32, 64):
        for kind in ("emit", "pty"):
            result.append(Case(f"concurrent/{kind}/{width}", kind, MIB, width=width))
    result.append(Case("retained/genuine", "retention", warmups=10, iterations=1000))
    return result


def terminal_wire(size, onlcr):
    """Exact byte sequence emitted by pty-large on the observed terminal."""
    block = bytes(range(256))
    unit = block.replace(b"\n", b"\r\n") if onlcr else block
    cycles, tail = divmod(size, len(block))
    data = unit * cycles + (block[:tail].replace(b"\n", b"\r\n") if onlcr else block[:tail])
    return len(data), hashlib.sha256(data).hexdigest()


def terminal_mode(parity_output, profile):
    observed = set()
    for mode in ("jvm", "native-image"):
        lane = parity_output / profile / mode
        native = {row["id"]: row for row in json.loads((lane / "native-observations.json").read_text())}
        for name in ("pty-exit-before-reader", "pty-large-delayed"):
            request = json.loads((lane / "requests" / (name + ".json")).read_text())
            _, workload, payload = shlex.split(request["process"]["commandLine"])
            if workload != "pty-large" or int(payload) < 256:
                raise ValueError("Unexpected terminal calibration workload")
            wire = (native[name]["stdoutBytes"], native[name]["stdoutSha256"])
            possible = (False,) if profile == "bubblewrap" else (False, True)
            matches = [onlcr for onlcr in possible if terminal_wire(int(payload), onlcr) == wire]
            if len(matches) != 1:
                raise AssertionError(f"Unexpected upstream terminal bytes in {profile}/{mode}/{name}: {wire}")
            observed.add(matches[0])
    if len(observed) != 1:
        raise AssertionError("Upstream terminal modes differed between independent same-policy controls")
    return observed.pop()


def load_driver(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    driver = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(driver)
    return driver


def build(tools, jar, java_cp, workspace):
    probe = ROOT / "tests/performance"
    sources = [*sorted(probe.glob("*.java")), PARITY / "PolicyCorpus.java", PARITY / "Observations.java",
               ROOT / "tests/lifetime/NativeLifetimeFixture.java"]
    cp = tools.compile_tests(sources, java_cp, workspace / "classes")
    lifetime = ROOT / "tests/lifetime"
    fixtures = load_driver("performance_lifetime", lifetime / "run_suite.py")
    fixture_dir = workspace / "lifetime"
    fixture_dir.mkdir()
    fixture_env, config = fixtures.fixtures(fixture_dir, [lifetime / "NativeLifetimeFixture.java"])
    metadata = config / "reachability-metadata.json"
    # Native Image discovers the fixture metadata on this run's classpath.
    # Its full contents and relative names are part of the compiled-image key.
    metadata_dir = workspace / "classes/META-INF/native-image/io.github.izuloom.korda.tests/performance"
    metadata_dir.mkdir(parents=True)
    shutil.copyfile(metadata, metadata_dir / metadata.name)
    parity = load_driver("performance_image_build", ROOT / "tests/integration/linux/check.py")
    flags = [*parity.IMAGE_FLAGS, "--initialize-at-run-time=io.github.izuloom.korda.mxc.tests.NativeLifetimeFixture"]
    image = parity.native_image(tools.java_tool("native-image"), sources, jar, cp, ROOT / "target/performance/compiled",
                                main_class=MAIN, name="performance", flags=flags)
    return {"jvm": [tools.java_tool("java"), "-Xmx256m", "--enable-native-access=ALL-UNNAMED", "-cp", cp, MAIN],
            "native-image": [str(image), "-Xmx256m"]}, fixture_env["MXC_TEST_LIFETIME_FIXTURE"]


def read_samples(command, environment, iterations, timeout, *, observe_decoder=False, progress_events=None):
    result, counters = run_sampled([str(argument) for argument in command], cwd=ROOT, env=environment, timeout=timeout,
                                    observe_decoder=observe_decoder, progress_events=progress_events)
    if result.returncode:
        for line in result.stdout.splitlines():
            if line.startswith("NATIVE_CHILD "):
                print(line, flush=True)
        raise RuntimeError(f"Workload failed ({result.returncode}): {result.stderr[-4000:]} {result.stdout[-240:]}")
    rows = [json.loads(line.removeprefix("SAMPLE ")) for line in result.stdout.splitlines() if line.startswith("SAMPLE ")]
    if len(rows) != iterations:
        raise ValueError(f"Expected {iterations} successful measurements; observed {len(rows)}")
    quiescent = [json.loads(line.removeprefix("QUIESCENT ")) for line in result.stdout.splitlines()
                 if line.startswith("QUIESCENT ")]
    return rows, counters, quiescent


def first_reply_refused(mode, stderr):
    if mode == "native":
        match = re.search(r"(?m)^TimeoutError: PING_REPLY_REQUIRED_BEFORE_EOF "
                          r"\(delivered=4096, replyBytes=0, afterDelivery=(\d+)ns\)$", stderr)
        return match is not None and int(match.group(1)) >= 5_000_000_000
    return any(line == "Caused by: java.lang.AssertionError: PING_REPLY_REQUIRED_BEFORE_EOF after first 4096 bytes delivered"
               for line in stderr.splitlines())


def summarize(rows, counters, quiescent):
    distribution = {"latencyNanos": summary([row["latencyNanos"] for row in rows]), "processResources": counters}
    if rows[0].get("bytes", 0):
        distribution["bytesPerSecond"] = summary([row["bytes"] * 1e9 / row["latencyNanos"] for row in rows])
    for key in ("childrenNanos", "spawnNanos", "transferNanos", "waitNanos", "cleanupNanos"):
        if key in rows[0]:
            distribution[key] = summary([duration for row in rows for duration in row[key]])
    if "cacheBytes" in rows[0]:
        distribution["cacheBytes"] = summary([row["cacheBytes"] for row in rows])
    if "observationNanos" in rows[0]:
        distribution["observationNanos"] = summary([row["observationNanos"] for row in rows])
    admitted = [row["atAdmission"] for row in rows if row.get("atAdmission")]
    if admitted:
        distribution["simultaneousAdmission"] = {name: max(row[name] for row in admitted) for name in admitted[0]}
    if quiescent:
        distribution["quiescence"] = quiescent[-1]
    return distribution


def record(raw_path, key, rows, counters, quiescent, evidence):
    with raw_path.open("a") as log:
        print(json.dumps({"series": key, "samples": rows, "processResources": counters, "quiescence": quiescent}), file=log)
    evidence["series"][key] = summarize(rows, counters, quiescent)


def command_for(mode, case, launchers, root, workload, profile, library, requests):
    if mode == "native":
        return [sys.executable, ROOT / "tests/performance/native.py", library, requests[case.name], json.dumps(case.native())]
    kind = "cohort-" + case.kind if case.name.startswith("concurrent/") else case.kind
    return [*launchers[mode], root, workload, profile, kind, case.size, case.stream, case.width, case.warmups,
            case.iterations, *(case.terminal_wire or ())]


class BackendUnavailable(FileNotFoundError):
    """A missing backend prerequisite permits probing the next configured profile."""


def failure_status(error):
    if isinstance(error, BackendUnavailable) or support.missing_prerequisite(error):
        return "blocked"
    return "failed"


def record_decoder_threads(decoder, mode, maximum):
    # A decoder can finish between /proc samples. Keep each mode's observation independent.
    decoder["maxObservedThreadsByMode"][mode] = maximum or None
    if decoder["XZ_DEFAULTS"] == "-T1" and maximum > 1:
        raise AssertionError(f"{mode} LXC rootfs decoder exceeded the selected single thread")


def measure_profile(profile, private, output, workload, root, parity, tools, jar, classpath, library, machine,
                    baseline, repeat_summaries, verify_only, reports):
    launchers, fixture = build(tools, jar, classpath, private)
    env = dict(support.environment(private, profile), MXC_TEST_LIFETIME_FIXTURE=str(fixture))
    cases = workloads(machine["host"]["defaultPipeCapacity"])
    requests = {}
    # Re-run the real integrated parity gate for this exact artifact and profile;
    # a prior run's receipt can never grant permission to benchmark a broken host.
    status, prior = parity.run(profiles=[profile], modes=["jvm", "native-image"], output=output / "parity")
    if status:
        if status == 2:
            raise BackendUnavailable("Matched JVM/AOT/native backend parity unavailable: " + str(prior["lanes"]))
        raise AssertionError("Genuine backend parity failed: " + str(prior["lanes"]))
    if prior["jarSha256"] != machine["jarSha256"]:
        raise AssertionError("Parity consumed a different SDK")
    onlcr = terminal_mode(output / "parity", profile)
    cases = [replace(case, terminal_wire=terminal_wire(case.size, onlcr)) if case.kind.startswith("pty") else case
             for case in cases]
    evidence = {**machine, "candidateSha256": machine["jarSha256"], "backend": profile, "conditions": conditions(profile),
                "terminalOutputMode": "ONLCR" if onlcr else "raw",
                "sourceCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                "backendParity": prior["lanes"], "series": {},
                "sourceTreeClean": not subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT).strip(),
                "measurementLimits": ["Operation time includes byte verification and cleanup; cold launcher time includes setup.",
                                      "The workload duration includes preparation. Stream watchdogs observe IO progress, "
                                      "and the buffered-response control starts after the first 4096 bytes are delivered.",
                                      "OS RSS includes heap, native allocator, runtime and stacks; it is not a native-allocator count.",
                                      "A null LXC decoder thread count means no xz process was observed during sampling.",
                                      "FFM samples time 1024 real version calls; each includes pointer checking.",
                                      "Empirical quantiles and standard deviation describe the measured host, policy and cohort."],
                "runtimeMode": {"jvm": "Java 25, -Xmx256m", "native-image": "GraalVM -O2 compatibility, -Xmx256m",
                                "native": "Pinned C ABI via parity Reference; launcher wall includes the Python interpreter"}}
    # Every workload must produce identical verified bytes under its exact policy
    # in all three modes before timing any of them.
    checked = {}
    for case in cases:
        checked[case.name] = {}
        once = replace(case, warmups=0, iterations=1)
        for mode in ("jvm", "native-image", "native"):
            command = command_for(mode, once, launchers, root, workload, profile, library, requests)
            print(f"Verify {profile}/{mode}/{case.name}", flush=True)
            decoder = evidence["conditions"].get("rootfsDecoder") if case.name == "startup/empty" else None
            rows, counters, quiet = read_samples(command, dict(env, MXC_PERF_VERIFY="1"), 1, 240,
                                                observe_decoder=decoder is not None)
            if decoder is not None:
                record_decoder_threads(decoder, mode, counters["maxDecoderThreads"])
            request = root.parent / "requests" / (rows[0]["requestSha256"] + ".json")
            if mode == "jvm": requests[case.name] = request
            if request != requests[case.name] or not request.is_file() or support.digest(request) != rows[0]["requestSha256"]:
                raise AssertionError("Workload policy differs between modes")
            if case.name.startswith("concurrent/") and any(
                    rows[0]["atAdmission"].get(key) != case.width for key in ("liveHandles", "readyReaders")):
                raise AssertionError(f"{mode}/{case.name} did not admit all handles and readers")
            checked[case.name][mode] = {"requestSha256": rows[0]["requestSha256"], "verifiedBytes": rows[0]["bytes"],
                                        "verifiedWireBytes": rows[0]["wireBytes"],
                                        "atAdmission": rows[0]["atAdmission"], "quiescence": quiet[-1]["after"]}
    positive = Case("interactive/EOF-control", "buffered-control", 65536, warmups=0, iterations=1)
    negative = replace(positive, kind="ping-buffered")
    for mode in ("jvm", "native-image", "native"):
        command = command_for(mode, positive, launchers, root, workload, profile, library, requests)
        rows, _, _ = read_samples(command, env, 1, 240)
        request = root.parent / "requests" / (rows[0]["requestSha256"] + ".json")
        if mode == "jvm": requests[positive.name] = request
        if request != requests[positive.name]:
            raise AssertionError("Buffered echo controls did not use the same policy")
        input_witness = root / "delayed-input.bin"
        if not input_witness.is_file() or input_witness.stat().st_size != positive.size:
            raise AssertionError(f"{mode} ordinary buffered responder did not consume all {positive.size} bytes")
        input_witness.unlink()
        command = command_for(mode, negative, launchers, root, workload, profile, library, requests)
        failure = subprocess.run(list(map(str, command)), env=env, cwd=ROOT, capture_output=True, text=True, timeout=240)
        consumed = input_witness.stat().st_size if input_witness.is_file() else None
        if failure.returncode == 0 or not first_reply_refused(mode, failure.stderr) or consumed != 4096:
            raise AssertionError(f"{mode} buffered-only responder exit={failure.returncode}, consumed={consumed}: "
                                 + failure.stderr[-2000:])
    support.selected_cache(Path(env["XDG_CACHE_HOME"]), machine["host"]["runtimeId"])
    evidence["policySha256"] = hashlib.sha256(json.dumps({k: support.digest(v) for k, v in requests.items()},
                                                          sort_keys=True).encode()).hexdigest()
    evidence["imageBytes"] = Path(launchers["native-image"][0]).stat().st_size
    evidence["embeddedRuntimeResources"] = embedded_resources(jar, evidence["runtimeFamilies"], private, launchers, env)
    # A large configured capacity must not preallocate every endpoint. Eight
    # simultaneous children would reserve 384 MiB per process if queues were eager.
    pressure = Case("memory/incremental", "emit", 65536, "both", width=8, warmups=1, iterations=1)
    evidence["memoryPressure"] = {}
    for mode in ("jvm", "native-image"):
        limited = dict(launchers)
        limited[mode] = ["-Xmx32m" if str(arg) == "-Xmx256m" else arg for arg in launchers[mode]]
        command = command_for(mode, pressure, limited, root, workload, profile, library, requests)
        rows, counters, quiet = read_samples(command, dict(env, MXC_PERF_VERIFY="1",
                                             MXC_PERF_STREAM_BYTES=str(16 * MIB)), 1, 240)
        evidence["memoryPressure"][mode] = summarize(rows, counters, quiet)
    # Validate all shutdown placements before throughput is timed.
    for mode in ("jvm", "native-image"):
        for placement in ("blocked-input", "blocked-output", "descendant", "fixture-cancel", "fixture-lifecycle"):
            command = [*launchers[mode], "retention-probe", root, workload, profile, placement, 1]
            read_samples(command, env, 1, 180)
    evidence["verifiedWorkloads"] = checked
    evidence["verifiedControls"] = {"pingEOFResponder": ["ordinary-echo-complete", "interactive-deadline-confirmed"],
                                    "shutdownPlacements": ["blocked-input", "blocked-output", "descendant", "fixture-cancel",
                                                           "fixture-lifecycle"]}
    (reports / "correctness.json").write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
    if verify_only:
        return

    raw = output / "samples.jsonl"
    raw.write_text("")
    for case in cases:
        for mode in ("native", "jvm", "native-image"):
            print(f"Measure {mode} {case.name} ({case.warmups} warmups, {case.iterations} samples)", flush=True)
            command = command_for(mode, case, launchers, root, workload, profile, library, requests)
            # Only a completed, verified wave renews this per-wave watchdog.
            # The budget includes preparation, IO and physical cleanup.
            rows, counters, quiet = read_samples(command, env, case.iterations, 240,
                                                 progress_events=case.warmups + case.iterations)
            record(raw, mode + "/" + case.name, rows, counters, quiet, evidence)
            if case.name.startswith("startup/"):
                cold(case, mode, launchers, root, workload, profile, library, requests, env, raw, evidence, private)
    for mode in ("jvm", "native-image"):
        for placement in ("blocked-input", "blocked-output", "descendant", "fixture-cancel", "fixture-lifecycle"):
            count = 10000 if placement == "fixture-lifecycle" else 100
            command = [*launchers[mode], "retention-probe", root, workload, profile, placement, count]
            rows, counters, quiet = read_samples(command, env, count, 240, progress_events=count + 1)
            record(raw, mode + "/" + placement, rows, counters, quiet, evidence)
    for mode in ("jvm", "native-image"):
        rows, counters, quiet = read_samples([*launchers[mode], "ffm-crossing"], env, 30, 180)
        record(raw, mode + "/ffm-version/1024-calls", rows, counters, quiet, evidence)
    evidence["cacheBytes"] = sum(path.stat().st_size for path in Path(env["XDG_CACHE_HOME"]).rglob("*") if path.is_file())
    evidence["samplesSha256"] = support.digest(raw)
    evidence["repeatRuns"] = [json.loads(path.read_text()) for path in repeat_summaries]
    evidence["regressionComparison"] = compare_baseline(evidence, baseline)
    del evidence["repeatRuns"]
    (reports / "summary.json").write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n")


def cold(case, mode, launchers, root, workload, profile, library, requests, env, raw, evidence, private):
    once = replace(case, warmups=0, iterations=1)
    command = command_for(mode, once, launchers, root, workload, profile, library, requests)
    for cache_state in (("direct",) if mode == "native" else ("cold-cache", "warm-cache")):
        walls, opens, usage = [], [], []
        for i in range(-10, 50):
            with tempfile.TemporaryDirectory(prefix="cold-", dir=private) as temporary:
                selected = dict(env, XDG_CACHE_HOME=temporary) if cache_state == "cold-cache" else env
                rows, counters, _ = read_samples(command, dict(selected, MXC_PERF_COLD_LAUNCH="1"), 1, 180)
                if mode != "native": support.selected_cache(Path(selected["XDG_CACHE_HOME"]), evidence["host"]["runtimeId"])
                if i >= 0:
                    cache_used = sum(p.stat().st_size for p in Path(selected["XDG_CACHE_HOME"]).rglob("*") if p.is_file())
                    walls.append({"latencyNanos": counters["elapsedNanos"], "cacheBytes": cache_used if mode != "native" else 0})
                    opens.append({"latencyNanos": rows[0]["openNanos"]})
                    usage.append(counters)
        key = mode + "/cold-launch/" + cache_state + "/" + case.name
        record(raw, key, walls, usage, [], evidence)
        record(raw, key + "/open", opens, usage, [], evidence)


def embedded_resources(jar, families, private, launchers, env):
    observed = {}
    with zipfile.ZipFile(jar) as archive:
        for family, inventory in families.items():
            paths = private / (family + "-embedded.txt")
            with paths.open("w") as expected:
                for name in sorted(archive.namelist()):
                    if name.startswith("META-INF/korda-mxc/" + family + "/") and not name.endswith("/"):
                        print(hashlib.sha256(archive.read(name)).hexdigest(), name, file=expected)
            actual = json.loads(subprocess.check_output([*launchers["native-image"], "embedded", paths], env=env, text=True))
            if actual["uncompressedBytes"] != inventory["uncompressedBytes"] or actual["resourceCount"] == 0:
                raise AssertionError(f"Embedded resource totals differ for {family}")
            observed[family] = actual
    return observed


def sidecar_inventory(jar, evidence):
    for suffix in ("sources", "javadoc"):
        sidecar = jar.with_name(jar.stem + "-" + suffix + ".jar")
        if not sidecar.is_file():
            sidecar = ROOT / "modules/mxc/target" / sidecar.name
        evidence[suffix + "JarBytes"] = sidecar.stat().st_size
        evidence[suffix + "JarSha256"] = support.digest(sidecar)


def verify_without_backend(scope, deferred):
    """Use the real JAR and images for checks that make no isolated process launch."""
    output = ROOT / "target/performance/no-backend"
    tools, jar, classpath, _, evidence = support.candidate(output)
    sidecar_inventory(jar, evidence)
    evidence.update(candidateSha256=evidence["jarSha256"],
                    sourceCommit=subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                    validationProfile=scope, deferredBackendProfiles=deferred, backendMeasurements="not_run",
                    independentControls={})
    with tempfile.TemporaryDirectory(prefix=".korda-perf-controls-", dir=Path.home()) as directory:
        private = Path(directory)
        launchers, fixture = build(tools, jar, classpath, private)
        evidence["imageBytes"] = Path(launchers["native-image"][0]).stat().st_size
        cache = private / "cache"
        cache.mkdir(mode=0o700)
        env = dict(os.environ, XDG_CACHE_HOME=str(cache), MXC_TEST_LIFETIME_FIXTURE=str(fixture))
        evidence["embeddedRuntimeResources"] = embedded_resources(jar, evidence["runtimeFamilies"], private, launchers, env)
        for mode in ("jvm", "native-image"):
            rows, _, _ = read_samples([*launchers[mode], "ffm-crossing"], env, 30, 180)
            controls = {"verifiedNativeVersionCalls": sum(row["calls"] for row in rows)}
            for placement, count in (("fixture-cancel", 100), ("fixture-lifecycle", 10000)):
                # The controlled C fixture never requests a sandbox or executes a child command.
                command = [*launchers[mode], "retention-probe", private / "controls", fixture,
                           "native-fixture-only", placement, count]
                _, _, quiet = read_samples(command, env, count, 240, progress_events=count + 1)
                controls[placement] = {"iterations": count, "quiescence": quiet[-1]}
            evidence["independentControls"][mode] = controls
        support.selected_cache(cache, evidence["host"]["runtimeId"])
    (output / "resources.json").write_text(json.dumps(evidence, sort_keys=True, indent=2) + "\n")
    print("Verified packaged footprint, both embedded runtime families, real FFM and controlled native lifetimes for "
          + evidence["jarSha256"] + ". Backend timing deferred: " + json.dumps(deferred, sort_keys=True), flush=True)


@contextmanager
def fixed_fixture(path):
    """Acquire a fresh named fixture exclusively. Existing paths are never reused or removed."""
    if not path.is_absolute() or not path.name or path.name == ".." or path.parent.resolve(strict=True) != path.parent:
        raise ValueError("The fixed fixture needs an absolute canonical path under an existing directory")
    for component in (path.parent, *path.parent.parents):
        info = component.lstat()
        if (not stat.S_ISDIR(info.st_mode) or info.st_uid not in (0, os.geteuid())
                or (info.st_mode & 0o022 and not info.st_mode & stat.S_ISVTX)):
            raise ValueError(f"Untrusted parent of fixed fixture: {component}")
    flags = os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY
    parent_fd = os.open(path.parent, flags)
    try:
        os.mkdir(path.name, 0o700, dir_fd=parent_fd)
        child_fd = os.open(path.name, flags, dir_fd=parent_fd)
        try:
            yield path
        finally:
            try:
                if not os.path.samestat(os.fstat(child_fd), os.stat(path.name, dir_fd=parent_fd, follow_symlinks=False)):
                    raise RuntimeError("Refusing to remove a replaced fixture directory")
                shutil.rmtree(path.name, dir_fd=parent_fd)
            finally:
                os.close(child_fd)
    finally:
        os.close(parent_fd)


@contextmanager
def report_publication(output, *, verify_only):
    """Publish a run's evidence only after its guests and workload fixtures have closed."""
    output.mkdir(parents=True, exist_ok=True)
    names = ("correctness.json", "summary.json")
    with (output / "measurement.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise RuntimeError(f"A performance measurement is active in {output}") from error

        # Save earlier receipts for explicit comparisons, including when the
        # caller passed the previous canonical summary itself as --baseline.
        previous = {}
        existing = [output / name for name in (*names, "samples.jsonl") if (output / name).is_file()]
        if existing:
            archive = Path(tempfile.mkdtemp(prefix="previous-receipts-", dir=output))
            for current in existing:
                prior = archive / current.name
                previous[current.resolve()] = prior
                current.replace(prior)

        def resolve_prior(path):
            return previous.get(path.resolve(), path) if path is not None else None

        with tempfile.TemporaryDirectory(prefix="pending-receipts-", dir=output) as destination:
            pending = Path(destination)
            yield pending, resolve_prior
            expected = names[:1] if verify_only else names
            if {path.name for path in pending.iterdir() if path.is_file()} != set(expected):
                raise RuntimeError("Missing or unexpected performance receipts for completed run")
            for name in expected:
                (pending / name).replace(output / name)


def run_profile(profile, args, inherited_fds, parity):
    output = ROOT / "target/performance" / profile
    with report_publication(output, verify_only=args.verify_only) as (reports, resolve_prior):
        tools, jar, classpath, library, evidence = support.candidate(output)
        evidence["inheritedSoftFdLimit"] = inherited_fds
        missing = support.backend_missing(profile, evidence["host"])
        if missing:
            raise BackendUnavailable(missing)
        sidecar_inventory(jar, evidence)
        with tempfile.TemporaryDirectory(prefix=".korda-perf-", dir=Path.home()) as private, ExitStack() as stack:
            try:
                directory = stack.enter_context(fixed_fixture(args.fixture_path)) if args.fixture_path is not None else None
                workload, scratch = stack.enter_context(parity.profile_fixture(profile, support.workload(output / "fixtures"),
                                                                               directory=directory))
                evidence["fixedFixturePath"] = str(directory) if directory else None
            except parity.BackendFixtureUnavailable as error:
                raise BackendUnavailable(str(error)) from error
            if args.lxc_guest == "ubi9-micro" and profile.startswith("lxc-"):
                evidence["lxcGuest"] = stack.enter_context(private_guest(scratch.parent if scratch else Path(private)))
            measure_profile(profile, Path(private), output, workload, scratch or output / "sandbox", parity,
                            tools, jar, classpath, library, evidence, resolve_prior(args.baseline),
                            [resolve_prior(path) for path in args.repeat_summary], args.verify_only, reports)
    receipt = output / ("correctness.json" if args.verify_only else "summary.json")
    print(f"C07 {profile} verified; evidence at {receipt}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backend", choices=("bubblewrap", "lxc-unprivileged", "lxc-privileged"),
                        default=os.environ.get("MXC_PERFORMANCE_BACKEND"))
    parser.add_argument("--lxc-guest", choices=("configured", "ubi9-micro"),
                        default=os.environ.get("MXC_PERFORMANCE_LXC_GUEST"),
                        help="Ordinary hosted LXC benchmarks use the signed UBI9 Micro image. "
                             "Local and release benchmarks default to the configured guest.")
    parser.add_argument("--fixture-path", type=Path, default=os.environ.get("MXC_PERFORMANCE_FIXTURE_PATH"),
                        help="Repeat a benchmark with the identical private fixture path. Supply a new absolute name "
                             "under a trusted parent accessible to the backend (such as /var/tmp). "
                             "The path is created exclusively and removed after each profile.")
    parser.add_argument("--verify-only", action="store_true", help="Run real workload parity and byte correctness only")
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--repeat-summary", type=Path, action="append", default=[],
                        help="Summary from an independent run of this same candidate for regression confirmation")
    args = parser.parse_args()
    parity = load_driver("performance_parity", ROOT / "tests/integration/linux/check.py")
    scope, profiles, deferred = parity.backend_scope([args.backend] if args.backend else None)
    hosted = scope == "hosted-linux-integration"
    if args.lxc_guest is None:
        args.lxc_guest = "ubi9-micro" if hosted else "configured"
    if args.lxc_guest not in ("configured", "ubi9-micro"):
        parser.error("Unknown LXC performance guest")
    if args.repeat_summary and (not args.baseline or len(args.repeat_summary) != 2
                                or len({p.resolve() for p in args.repeat_summary}) != 2):
        parser.error("Regression confirmation requires --baseline and two distinct --repeat-summary files")
    subprocess.run([sys.executable, "-m", "unittest", "test_comparison", "test_watchdog"],
                   cwd=ROOT / "tests/performance", check=True)
    # Simultaneously open 64 upstream PTY sessions, including the input and
    # output bridges, before draining. Apply the same process limit to all modes.
    initial_fds, hard_fds = resource.getrlimit(resource.RLIMIT_NOFILE)
    wanted_fds = 4096 if hard_fds == resource.RLIM_INFINITY else min(4096, hard_fds)
    if initial_fds != resource.RLIM_INFINITY and initial_fds < wanted_fds:
        resource.setrlimit(resource.RLIMIT_NOFILE, (wanted_fds, hard_fds))
    if not profiles:
        verify_without_backend(scope, deferred)
        return 0 if hosted else 2

    if args.lxc_guest == "ubi9-micro" and any(profile.startswith("lxc-") for profile in profiles):
        subprocess.run([sys.executable, ROOT / "tests/performance/test_fixture.py"], cwd=ROOT, check=True)
    statuses = {}
    reasons = {}
    for profile in profiles:
        try:
            run_profile(profile, args, initial_fds, parity)
            statuses[profile] = "correctness_verified" if args.verify_only else "measured"
        except (AssertionError, OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            statuses[profile] = failure_status(error)
            reasons[profile] = str(error)
            print(f"{statuses[profile].upper()} {profile}: {error}", file=sys.stderr, flush=True)
    print(json.dumps({"performanceProfiles": statuses, "deferredProfiles": deferred, "observedReasons": reasons,
                      "validationProfile": scope}, sort_keys=True))
    if "failed" in statuses.values():
        return 1
    return 2 if "blocked" in statuses.values() or (scope == "full" and deferred) else 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except FileNotFoundError as error:
        status = failure_status(error)
        print(f"{status.upper()} performance: {error}", file=sys.stderr)
        raise SystemExit(2 if status == "blocked" else 1)
