"""Direct pinned C-ABI baseline using the identical serialized SDK requests."""
import argparse
from concurrent.futures import ThreadPoolExecutor, wait
import hashlib
import json
import os
from pathlib import Path
import sys
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/integration/parity"))
from upstream import Reference


def checksum(size):
    block = bytes(range(256)) * 256
    digest = hashlib.sha256()
    for offset in range(0, size, len(block)):
        digest.update(block[:min(len(block), size - offset)])
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("lib", type=Path)
    parser.add_argument("request", type=Path)
    parser.add_argument("spec")
    args = parser.parse_args()
    spec = json.loads(args.spec)
    request = args.request.read_text()
    wire_out, expected_out = spec.get("terminalWire") or (spec["stdout"], checksum(spec["stdout"]))
    expected_err = checksum(spec["stderr"])
    before = time.monotonic_ns()
    reference = Reference(args.lib)
    opened = time.monotonic_ns() - before

    start_together = threading.Barrier(spec["width"], timeout=60)
    admission = {}
    def count_admission():
        tasks = list(Path("/proc/self/task").iterdir())
        bridges = 0
        for task in tasks:
            try:
                name = (task / "comm").read_text().strip()
            except FileNotFoundError:
                continue
            if name.startswith(("mxc-pty-input-b", "mxc-pty-output-")):
                bridges += 1
        admission.update({"fds": len(list(Path("/proc/self/fd").iterdir())), "osThreads": len(tasks),
                          "ptyBridges": bridges, "liveHandles": spec["width"]})
    all_spawned = threading.Barrier(spec["width"], action=count_admission, timeout=60)

    gate = Path(json.loads(request)["process"]["cwd"]) / ".korda-c07-transfer" if spec.get("cohort") else None
    if gate is not None and gate.exists():
        raise ValueError("Concurrent workload gate already exists")
    def release_readers():
        admission["readyReaders"] = spec["width"]
        gate.touch(exist_ok=False)
    ready = threading.Barrier(spec["width"], action=release_readers, timeout=60) if gate is not None else None

    def child(slot):
        start_together.wait()
        start = time.monotonic_ns()
        acquired = admitted = 0
        def enter_cohort():
            nonlocal acquired, admitted
            acquired = time.monotonic_ns()
            all_spawned.wait()
            admitted = time.monotonic_ns()
        try:
            result = reference.run(request, input_length=spec["input"], pty=spec["pty"],
                                   read_delay_ms=spec["delay"], retain=False, round_trip_bytes=spec["roundTripBytes"],
                                   io_idle_timeout=spec["ioIdleTimeout"], first_reply_timeout=spec["firstReplyTimeout"],
                                   on_started=enter_cohort, on_io_ready=ready.wait if ready else None)
        except BaseException as failure:
            all_spawned.abort()
            if ready: ready.abort()
            if os.environ.get("MXC_PERF_VERIFY"):
                print("NATIVE_CHILD " + json.dumps({
                    "slot": slot, "failure": str(failure), "exception": type(failure).__name__,
                    "spawnNanos": acquired - start if acquired else None,
                    "admissionWaitNanos": admitted - acquired if admitted else None,
                    "totalWithCleanupNanos": time.monotonic_ns() - start}, sort_keys=True), flush=True)
            raise
        receipt = {"slot": slot, "spawnNanos": (acquired or time.monotonic_ns()) - start,
                   "admissionWaitNanos": admitted - acquired, **result}
        if os.environ.get("MXC_PERF_VERIFY"):
            print("NATIVE_CHILD " + json.dumps(receipt, sort_keys=True), flush=True)
        if result["status"] != 0:
            all_spawned.abort()
            if ready: ready.abort()
            raise AssertionError(f"Native baseline launch failed ({result['status']}): {result.get('nativeDetail')}")
        elapsed = time.monotonic_ns() - start  # Includes the native reference's finally/destructor.
        expected = {"status": 0, "exitCode": 0, "timedOut": False, "inputBytes": spec["input"],
                    "stdoutBytes": wire_out, "stderrBytes": spec["stderr"],
                    "stdoutSha256": expected_out, "stderrSha256": expected_err}
        if any(result.get(key) != value for key, value in expected.items()):
            raise AssertionError("Native baseline differs: " + json.dumps({"expected": expected, "actual": receipt}, sort_keys=True))
        return elapsed

    fds = Path("/proc/self/fd")
    baseline = len(list(fds.iterdir()))
    with ThreadPoolExecutor(max_workers=spec["width"]) as pool:
        for iteration in range(-spec["warmups"], spec["iterations"]):
            before = time.monotonic_ns()
            try:
                futures = [pool.submit(child, slot) for slot in range(spec["width"])]
                _, pending = wait(futures, timeout=180)
                if pending:
                    all_spawned.abort()
                    if ready: ready.abort()
                    raise TimeoutError("Native cohort did not finish preparation, IO and cleanup within 180s")
                values = [future.result() for future in futures]
            finally:
                if gate is not None: gate.unlink(missing_ok=True)
            elapsed = time.monotonic_ns() - before
            if iteration >= 0:
                print("SAMPLE " + json.dumps({"latencyNanos": elapsed, "childrenNanos": values,
                      "bytes": spec["width"] * (spec["input"] + spec["stdout"] + spec["stderr"]),
                      "wireBytes": spec["width"] * (spec["input"] + wire_out + spec["stderr"]),
                      "openNanos": opened, "atAdmission": admission, "requestSha256": hashlib.sha256(request.encode()).hexdigest()}),
                      flush=True)
            else:
                print("VERIFIED_WARMUP", flush=True)

    after = len(list(fds.iterdir()))
    if after > baseline:
        raise AssertionError(f"Native reference retained descriptors: {baseline} -> {after}")
    print("QUIESCENT " + json.dumps({"before": {"fds": baseline}, "after": {"fds": after}}))


if __name__ == "__main__":
    main()
