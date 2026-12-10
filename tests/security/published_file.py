"""Compare application reads during atomic updates within the same granted directory."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import threading
import time

import network_services


FIRST = b"revision one\n" * 256
SECOND = b"revision two\n" * 256
READER = """from pathlib import Path
import json, sys, time

directory = Path(sys.argv[1])
document = directory / "current.txt"
first = b"revision one\\n" * 256
second = b"revision two\\n" * 256
assert document.read_bytes() == first
(directory / "ready").touch()
counts = [0, 0]
deadline = time.monotonic() + 30
while not (directory / "published").exists():
    if time.monotonic() >= deadline:
        raise RuntimeError("The document publisher did not complete")
    value = document.read_bytes()
    if value == second:
        counts[1] += 1
        if counts[1] == 1:
            (directory / "saw-second").touch()
    elif value == first:
        counts[0] += 1
        if counts[1] and not (directory / "saw-restored").exists():
            (directory / "saw-restored").touch()
    else:
        raise RuntimeError("Read an incomplete version of the granted document")
assert min(counts) > 0 and document.read_bytes() == first
(directory / "counts.json").write_text(json.dumps(counts))
print("korda-mxc-public-security-control")
"""


def publish(directory, stopped):
    def await_reader(name):
        deadline = time.monotonic() + 45
        while not (directory / name).exists():
            if stopped.wait(.01) or time.monotonic() >= deadline:
                raise RuntimeError("The document reader did not acknowledge " + name)

    def replace(content):
        staging = directory / "staging.txt"
        staging.write_bytes(content)
        staging.replace(directory / "current.txt")

    await_reader("ready")
    replace(SECOND)
    await_reader("saw-second")
    replace(FIRST)
    await_reader("saw-restored")
    for _ in range(32):
        for content in (SECOND, FIRST):
            replace(content)
            time.sleep(.002)
    (directory / "published").touch()


def verify(reference, command, env, work, sandbox, run):
    directory = sandbox / "document-publication"
    directory.mkdir()
    request = network_services.network_request(work)
    request["process"]["commandLine"] = network_services.command_for(sandbox, "document-reader", READER, directory)
    request["process"]["timeout"] = 60000
    spec = work / "document-publication.json"
    spec.write_text(json.dumps(request))
    output_digest = hashlib.sha256(network_services.MARKER).hexdigest()
    observations = {}
    for engine in ("sdk", "native"):
        for name in ("ready", "saw-second", "saw-restored", "published"):
            (directory / name).unlink(missing_ok=True)
        # Retain host ownership of the report when the guest uses a mapped UID.
        report = directory / "counts.json"
        report.write_text("null")
        current = directory / "current.txt"
        current.write_bytes(FIRST)
        stopped = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as executor:
            worker = executor.submit(publish, directory, stopped)
            try:
                if engine == "sdk":
                    output = run([*command, "exact", spec], env).splitlines()
                    if (f"EXACT_STDOUT {len(network_services.MARKER)} {output_digest}" not in output
                            or "EXACT_RESULT 0 korda-mxc-public-security-control" not in output):
                        raise AssertionError("SDK document reader did not complete: " + str(output))
                else:
                    native = reference.run(spec.read_text(), retain=False, timeout=65)
                    if ((native["status"], native.get("exitCode"), native.get("timedOut"),
                         native.get("stdoutBytes"), native.get("stdoutSha256"))
                            != (0, 0, False, len(network_services.MARKER), output_digest)):
                        raise AssertionError("Native document reader did not complete: " + str(native))
                worker.result()
            finally:
                stopped.set()
        counts = json.loads(report.read_text())
        if (not isinstance(counts, list) or len(counts) != 2 or any(type(n) is not int or n <= 0 for n in counts)
                or not all((directory / name).is_file() for name in ("ready", "saw-second", "saw-restored", "published"))
                or current.read_bytes() != FIRST):
            raise AssertionError("Incomplete concurrent file observations: " + str(counts))
        observations[engine] = {"completeReadsByRevision": counts, "atomicPublications": 66}
    return {"status": "passed", "scope": "regular documents in the same granted directory",
            "requestSha256": hashlib.sha256(spec.read_bytes()).hexdigest(), "observations": observations}
