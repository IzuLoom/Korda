"""Measure the launched process and compare like-for-like C07 benchmark runs."""
import hashlib
import math
import os
from pathlib import Path
import platform
import resource
import re
import selectors
import signal
import statistics
import subprocess
import threading
import time
import json


def summary(values):
    samples = sorted(values)
    if not samples or any(not math.isfinite(x) or x < 0 for x in samples):
        raise ValueError("A distribution requires finite nonnegative observations")
    def percentile(p):
        return samples[math.ceil(p * len(samples)) - 1]
    return {"count": len(samples), "min": samples[0], "max": samples[-1],
            "p50": percentile(.50), "p95": percentile(.95), "p99": percentile(.99),
            "mean": statistics.fmean(samples), "stddev": statistics.pstdev(samples)}


def decoder_threads(root_pid):
    """Count OS threads of live xz decoders descended from the measured launcher."""
    high = 0
    for task in Path("/proc").glob("[0-9]*"):
        try:
            if (task / "comm").read_text().strip() != "xz":
                continue
            fields = (task / "stat").read_text().rpartition(")")[2].split()
            parent, threads = int(fields[1]), int(fields[17])
            while parent > 1 and parent != root_pid:
                fields = (Path("/proc") / str(parent) / "stat").read_text().rpartition(")")[2].split()
                parent = int(fields[1])
            if parent == root_pid:
                high = max(high, threads)
        except (FileNotFoundError, PermissionError, ProcessLookupError):
            continue
    return high


def completed_waves(child, timeout, expected):
    """Bound time without a verified wave, including final process/descriptor cleanup."""
    deadline = time.monotonic() + timeout
    stdout, stderr = bytearray(), bytearray()
    consumed = 0
    count = 0
    with selectors.DefaultSelector() as streams:
        streams.register(child.stdout, selectors.EVENT_READ, stdout)
        streams.register(child.stderr, selectors.EVENT_READ, stderr)
        while streams.get_map():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(f"No completed wave or process exit in {timeout}s ({count}/{expected} waves)")
            for key, _ in streams.select(remaining):
                data = os.read(key.fd, 65536)
                if not data:
                    streams.unregister(key.fileobj)
                    continue
                key.data.extend(data)
                if key.fileobj is child.stdout:
                    end = stdout.rfind(b"\n", consumed) + 1
                    if end > consumed:
                        lines = stdout[consumed:end].splitlines()
                        marks = sum(line == b"VERIFIED_WARMUP" or line.startswith(b"SAMPLE ") for line in lines)
                        consumed = end
                        if marks:
                            count += marks
                            if count > expected:
                                raise ValueError("More completed benchmark waves than requested")
                            deadline = time.monotonic() + timeout
    child.wait(timeout=max(0, deadline - time.monotonic()))
    if child.returncode == 0 and count != expected:
        raise ValueError(f"Successful process reported {count}/{expected} completed benchmark waves")
    return stdout.decode(child.stdout.encoding), stderr.decode(child.stderr.encoding)


def run_sampled(command, *, cwd, env, timeout, observe_decoder=False, progress_events=None):
    """Sample the benchmark process itself. SDK counters measure logical owners separately."""
    interval = .01
    peaks = {"peakRssBytes": 0, "peakFds": 0, "peakOsThreads": 0, "samples": 0,
             "fdSamples": 0, "fdSamplesDenied": 0}
    errors = []
    stop = threading.Event()
    initial_load = list(os.getloadavg())
    start = time.monotonic_ns()
    with subprocess.Popen(command, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          text=True, start_new_session=True) as child:
        proc = Path("/proc") / str(child.pid)
        def sample():
            try:
                while True:
                    try:
                        entries = (proc / "status").read_text().splitlines()
                    except (FileNotFoundError, ProcessLookupError):
                        return
                    for row in entries:
                        if row.startswith(("VmRSS:", "VmHWM:")):
                            peaks["peakRssBytes"] = max(peaks["peakRssBytes"], int(row.split()[1]) * 1024)
                        elif row.startswith("Threads:"):
                            peaks["peakOsThreads"] = max(peaks["peakOsThreads"], int(row.split()[1]))
                    if observe_decoder and peaks["samples"] % 10 == 0:
                        peaks["maxDecoderThreads"] = max(peaks.get("maxDecoderThreads", 0), decoder_threads(child.pid))
                    peaks["samples"] += 1
                    try:
                        descriptors = len(list((proc / "fd").iterdir()))
                    except (FileNotFoundError, ProcessLookupError):
                        return
                    except PermissionError:
                        # Linux can revoke access to fd/ as a task changes execution
                        # credentials or exits. Its independently readable status is valid.
                        peaks["fdSamplesDenied"] += 1
                    else:
                        peaks["fdSamples"] += 1
                        peaks["peakFds"] = max(peaks["peakFds"], descriptors)
                    if stop.wait(interval):
                        return
            except Exception as failure:
                errors.append(failure)
        sampler = threading.Thread(target=sample)
        sampler.start()
        try:
            if progress_events is None:
                stdout, stderr = child.communicate(timeout=timeout)
            else:
                stdout, stderr = completed_waves(child, timeout, progress_events)
            elapsed = time.monotonic_ns() - start
        except BaseException:
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait(timeout=10)
            raise
        finally:
            stop.set()
            sampler.join()
        result = subprocess.CompletedProcess(command, child.returncode, stdout, stderr)
    if errors:
        raise RuntimeError("Failed to sample the benchmark process") from errors[0]
    if result.returncode == 0 and (not peaks["fdSamples"] or not peaks["peakRssBytes"] or not peaks["peakOsThreads"]):
        raise RuntimeError("Incomplete Linux process resource observations: " + str(peaks))
    return result, {**peaks, "elapsedNanos": elapsed, "intervalMillis": round(1000 * interval),
                    "loadAverageBefore": initial_load, "loadAverageAfter": list(os.getloadavg())}


def lxc_configuration():
    """Fingerprint the caller's actual liblxc default config in this mount namespace."""
    observed = {"effectiveUid": os.geteuid(), "LXC_PATH": os.environ.get("LXC_PATH")}
    try:
        name = subprocess.check_output(["lxc-config", "lxc.default_config"], text=True,
                                       stderr=subprocess.PIPE, timeout=15).strip()
        path = Path(name)
        if not path.is_absolute():
            raise ValueError("lxc-config returned no absolute default-config path")
        observed.update(defaultConfigPath=str(path), defaultConfigSha256=hashlib.sha256(path.read_bytes()).hexdigest())
    except (OSError, ValueError, subprocess.SubprocessError) as failure:
        observed["defaultConfigUnavailable"] = str(failure)
    return observed


def conditions(profile):
    cpu = Path("/proc/cpuinfo").read_text().splitlines()
    model = next((row.partition(":")[2].strip() for row in cpu
                  if row.startswith(("model name", "Hardware"))), platform.machine())
    affinity = sorted(os.sched_getaffinity(0))
    governors = set()
    for core in affinity:
        path = Path(f"/sys/devices/system/cpu/cpu{core}/cpufreq/scaling_governor")
        if path.is_file():
            governors.add(path.read_text().strip())
    versions = {}
    tools = [("java", "-version"), ("native-image", "--version"), ("bwrap", "--version"),
             ("lxc-start", "--version"), ("rustc", "--version")]
    if profile.startswith("lxc-"):
        tools.append(("xz", "--version"))
    for tool, flag in tools:
        try:
            probe = subprocess.run([tool, flag], text=True, capture_output=True, timeout=15)
            versions[tool] = (probe.stdout + probe.stderr).strip() if probe.returncode == 0 else None
        except FileNotFoundError:
            versions[tool] = None
    flags = [word for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
             for word in os.environ.get(key, "").split() if re.fullmatch(r"-X(?:mx|ms|ss)\d+[kKmMgG]?", word)]
    backend = {}
    if profile.startswith("lxc-"):
        backend["lxcConfiguration"] = lxc_configuration()
        backend["rootfsDecoder"] = {
            "XZ_DEFAULTS": os.environ.get("XZ_DEFAULTS"), "XZ_OPT": os.environ.get("XZ_OPT"),
            "threadCountSource": "Peak /proc/<xz pid>/stat num_threads in descendants of each untimed empty launch",
            "maxObservedThreadsByMode": {}}
    return {**backend, "hostId": hashlib.sha256(Path("/etc/machine-id").read_bytes()).hexdigest(),
            "system": platform.system(), "distribution": platform.freedesktop_os_release().get("PRETTY_NAME"),
            "kernel": platform.release(), "cpu": platform.machine(), "cpuModel": model,
            "cpuAffinity": affinity, "cpuGovernors": sorted(governors), "libc": list(platform.libc_ver()),
            "fdLimit": list(resource.getrlimit(resource.RLIMIT_NOFILE)), "tools": versions, "environmentHeapFlags": flags, "loadAverage": list(os.getloadavg())}


def compare_baseline(current, path):
    """Three independent, comparable runs are required to confirm a regression."""
    if path is None:
        return {"status": "no_frozen_baseline"}
    baseline = json.loads(Path(path).read_text())
    repeats = [current, *current.get("repeatRuns", [])]
    records = [baseline, *repeats]
    expected = None
    measured = set()
    raw_samples = set()
    for record in records:
        if record.get("jarSha256") != record.get("candidateSha256"):
            raise ValueError("Measured JAR and reported candidate differ")
        lanes = record["backendParity"]
        for mode in ("jvm", "native-image"):
            lane = lanes.get(record["backend"] + "/" + mode, {})
            if lane.get("status") != "passed" or lane.get("positiveBackendAcceptance") is not True:
                raise ValueError("Comparison requires positive parity on the reported backend in both modes")
        series = record["series"]
        metrics = {name: {key: values[key] for key in ("latencyNanos", "bytesPerSecond") if key in values}
                   for name, values in series.items()}
        shape = {name: {key: data["count"] for key, data in values.items()} for name, values in metrics.items()}
        if not shape or any(fields.get("latencyNanos", 0) <= 0 for fields in shape.values()):
            raise ValueError("A timed summary with nonempty latency distributions is required")
        if expected is not None and shape != expected:
            raise ValueError("Comparison workloads, metrics or sample counts differ")
        expected = shape
        # Older summaries predate the raw digest. Differences in OS sampling metadata
        # cannot establish independent observations of the latency and throughput being compared.
        measurement = hashlib.sha256(json.dumps(metrics, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        raw = record.get("samplesSha256")
        if raw is not None and not re.fullmatch(r"[0-9a-f]{64}", raw):
            raise ValueError("Invalid raw sample digest")
        if measurement in measured or (raw is not None and raw in raw_samples):
            raise ValueError("Comparison receipts reuse the same measured run")
        measured.add(measurement)
        if raw is not None:
            raw_samples.add(raw)

    def identity(record):
        if not re.fullmatch(r"[0-9a-f]{40}", record.get("sourceCommit", "")) or not re.fullmatch(
                r"[0-9a-f]{64}", record.get("candidateSha256", "")):
            raise ValueError("Benchmarks must identify a full product commit and the measured JAR")
        host = dict(record["conditions"])
        host.pop("loadAverage", None)
        if "rootfsDecoder" in host:
            decoder = dict(host["rootfsDecoder"])
            observed = decoder.pop("maxObservedThreadsByMode", {})
            if decoder.get("XZ_DEFAULTS") == "-T1" and any(n is not None and n > 1 for n in observed.values()):
                raise ValueError("Recorded LXC decoder exceeded the selected single thread")
            host["rootfsDecoder"] = decoder
        return host, record["backend"], record["policySha256"], record.get("lxcGuest")
    comparable = identity(baseline)
    if any(run["backend"].startswith("lxc-") and
           not run["conditions"].get("lxcConfiguration", {}).get("defaultConfigSha256")
           for run in (baseline, *repeats)):
        return {"status": "conditions_unverified", "reason": "Missing LXC default-config digest"}
    if any(identity(run) != comparable for run in repeats):
        return {"status": "conditions_differ"}
    if any(run["candidateSha256"] != current["candidateSha256"] or run["sourceCommit"] != current["sourceCommit"]
           for run in repeats):
        raise ValueError("Repetitions must measure the same candidate")
    results = {}
    for name, base in baseline["series"].items():
        if any(name not in run["series"] for run in repeats):
            raise ValueError("Missing baseline workload: " + name)
        for key, quantile, slower in (("latencyNanos", "p95", True), ("bytesPerSecond", "p50", False)):
            if key not in base:
                continue
            reference = base[key][quantile]
            if reference <= 0:
                raise ValueError("A relative comparison requires a positive baseline")
            ratios = [run["series"][name][key][quantile] / reference for run in repeats]
            exceeds = [ratio > 1.2 if slower else ratio < .8 for ratio in ratios]
            if any(exceeds):
                results[name + "/" + key] = {"ratios": ratios, "investigate": len(ratios) >= 3 and all(exceeds[:3])}
    return {"status": "compared", "baselineCommit": baseline["sourceCommit"], "baselineJar": baseline["candidateSha256"],
            "repetitions": len(repeats), "regressions": results}
