"""Compare application reads during atomic updates within the same granted directory."""
from concurrent.futures import ThreadPoolExecutor
import errno
import hashlib
import json
from pathlib import Path
import tempfile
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


READ_ONLY_READER = r"""import errno, hashlib, json, os, sys, time
from pathlib import Path

document, writable = map(Path, sys.argv[1:])
previous = None
results = []
first = b"revision one\n" * 256
second = b"revision two\n" * 256
deadline = time.monotonic() + 35
for phase, expected in enumerate((first, second, first)):
    while True:
        with document.open("rb") as source:
            file = os.fstat(source.fileno())
            blob = source.read()
            readonly = bool(os.fstatvfs(source.fileno()).f_flag & os.ST_RDONLY)
        identity = (file.st_dev, file.st_ino)
        if blob not in (first, second) or not readonly:
            raise RuntimeError("The published document was incomplete or writable")
        if identity != previous:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("The next document generation did not arrive")
        time.sleep(.005)
    if blob != expected:
        raise RuntimeError("The publisher exposed an unexpected generation")
    try:
        with document.open("r+b"):
            raise RuntimeError("The read-only generation opened for writing")
    except OSError as failure:
        if failure.errno != errno.EROFS:
            raise
        write_errno = failure.errno
    digest = hashlib.sha256(blob).hexdigest()
    witness = writable / ("seen-" + str(phase))
    witness.write_text(digest)
    if witness.read_text() != digest:
        raise RuntimeError("The separate writable control did not persist")
    results.append({"device": file.st_dev, "inode": file.st_ino, "sha256": digest,
                    "readonly": readonly, "writeErrno": write_errno})
    previous = identity
print(json.dumps(results, sort_keys=True))
"""


def advance_generations(document, stages, writable, stopped):
    # The workload acknowledges a normal read before its host publisher installs the next generation.
    for phase, stage in enumerate(stages):
        deadline = time.monotonic() + 45
        witness = writable / ("seen-" + str(phase))
        while not witness.exists() or witness.stat().st_size != 64:
            if stopped.wait(.01) or time.monotonic() >= deadline:
                raise RuntimeError("No reader acknowledgement for generation " + str(phase))
        stage.replace(document)


def read_only_boundary(reference, command, env, work, sandbox, profile, run):
    writable = sandbox / "publication-witness"
    writable.mkdir()
    # A mapped guest only needs to search this directory and update the three precreated witnesses.
    writable.chmod(0o755)
    observations = {}
    with tempfile.TemporaryDirectory(prefix="mxc-publication-", dir=sandbox.parent) as owned:
        directory = Path(owned)
        directory.chmod(0o755)
        document = directory / "current.txt"
        request = network_services.network_request(work)
        request["filesystem"]["readonlyPaths"].append(str(directory))
        request["process"]["commandLine"] = network_services.command_for(
            sandbox, "readonly-publication", READ_ONLY_READER, document, writable)
        request["process"]["timeout"] = 60000
        spec = work / "readonly-publication.json"
        wire = json.dumps(request)
        spec.write_text(wire)
        versions = []
        expected = []
        for number, content in enumerate((FIRST, SECOND, FIRST)):
            # Keep all generations alive so SDK and C must report the same three kernel file identities.
            version = directory / ("version-" + str(number))
            version.write_bytes(content)
            version.chmod(0o666)
            stat = version.stat()
            versions.append(version)
            expected.append({"device": stat.st_dev, "inode": stat.st_ino, "sha256": hashlib.sha256(content).hexdigest(),
                             "readonly": True, "writeErrno": errno.EROFS})
        if len({row["inode"] for row in expected}) != 3:
            raise AssertionError("The publisher did not stage three separate regular files")
        stdout = json.dumps(expected, sort_keys=True)
        raw = (stdout + "\n").encode()
        digest = hashlib.sha256(raw).hexdigest()
        for engine in ("sdk", "native"):
            paths = [document, directory / "next.txt", directory / "restore.txt"]
            document.unlink(missing_ok=True)
            for phase, (path, version) in enumerate(zip(paths, versions)):
                path.hardlink_to(version)
                witness = writable / ("seen-" + str(phase))
                witness.write_bytes(b"")
                witness.chmod(0o666)
            stopped = threading.Event()
            with ThreadPoolExecutor(max_workers=1) as executor:
                worker = executor.submit(advance_generations, document, paths[1:], writable, stopped)
                try:
                    if engine == "sdk":
                        lines = [line for line in run([*command, "exact", spec], env).splitlines()
                                 if line.startswith("EXACT_")]
                        if lines != [f"EXACT_STDOUT {len(raw)} {digest}", "EXACT_RESULT 0 " + stdout]:
                            raise AssertionError(f"{profile} SDK publication evidence differs: {lines}")
                    else:
                        result = reference.run(wire, retain=False, timeout=65)
                        fields = ("status", "exitCode", "timedOut", "stdoutBytes", "stdoutSha256", "stderrBytes")
                        if tuple(result.get(key) for key in fields) != (0, 0, False, len(raw), digest, 0):
                            raise AssertionError(f"{profile} upstream publication evidence differs: {result}")
                    worker.result()
                finally:
                    stopped.set()
            witnesses = [(writable / ("seen-" + str(phase))).read_text() for phase in range(3)]
            if (witnesses != [row["sha256"] for row in expected] or document.read_bytes() != FIRST
                    or document.stat().st_ino != expected[-1]["inode"] or spec.read_text() != wire):
                raise AssertionError("The restored document, writable witnesses or request changed")
            observations[engine] = {"generations": expected, "stdoutSha256": digest, "atomicPublications": 2}
    return {"status": "passed", "scope": "live publication by the host through a fixed read-only guest mount",
            "requestSha256": hashlib.sha256(wire.encode()).hexdigest(), "observations": observations}
