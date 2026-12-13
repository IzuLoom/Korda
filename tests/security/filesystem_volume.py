"""Observe an explicitly granted regular file, fixed in-directory alias and persistent writes."""
import copy
import errno
import hashlib
import json
import os
from pathlib import Path
import tempfile

import network_services


INITIAL = b"korda mxc volume before\n"
UPDATED = b"korda mxc volume after\n"
PROGRAM = """import errno, json, os, sys
from pathlib import Path
directory, witness = sys.argv[1:]
initial = b"korda mxc volume before\\n"
updated = b"korda mxc volume after\\n"
plain = directory + "/document"
alias = directory + "/same-document"
if os.readlink(alias) != "document" or not os.path.samefile(plain, alias):
    raise RuntimeError("The test-owned fixed alias differs from its regular file")
for path in (plain, directory + "/./document", alias):
    with open(path, "rb") as stream:
        if stream.read() != initial:
            raise RuntimeError("The granted regular file had unexpected contents")
kernel_path = os.fsencode(directory)
for byte in (92, 32, 9, 10):
    kernel_path = kernel_path.replace(bytes((byte,)), bytes((92,)) + format(byte, "03o").encode("ascii"))
mountpoint = any(line.split()[4] == kernel_path for line in Path("/proc/self/mountinfo").read_bytes().splitlines())
readonly = bool(os.statvfs(directory).f_flag & os.ST_RDONLY)
error = 0
try:
    with open(plain, "r+b") as stream:
        stream.write(updated)
        stream.truncate()
except OSError as failure:
    if failure.errno not in (errno.EROFS, errno.EACCES, errno.EPERM):
        raise
    error = failure.errno
with open(plain, "rb") as stream:
    if stream.read() != (initial if error else updated):
        raise RuntimeError("The child did not observe the expected file after its write")
with open(witness, "xb") as stream:
    stream.write(initial)
with open(witness, "rb") as stream:
    if stream.read() != initial:
        raise RuntimeError("The independent writable directory was unavailable")
os.unlink(witness)
print(json.dumps({"mountpoint": mountpoint, "readonly": readonly, "writeErrno": error}, sort_keys=True))
"""


def validate_observation(value, readonly, profile):
    if set(value) != {"mountpoint", "readonly", "writeErrno"} or any(
            type(value[key]) is not bool for key in ("mountpoint", "readonly")) or type(value["writeErrno"]) is not int:
        raise AssertionError(f"Malformed filesystem observation: {value}")
    if (not value["mountpoint"] or value["readonly"] != readonly
            or value["writeErrno"] != (errno.EROFS if readonly else 0)):
        raise AssertionError(f"{profile} did not expose the declared writable/read-only mount: {value}")


def observation(reference, command, env, work, run, name, request, marker, readonly, profile):
    wire = json.dumps(request)
    path = work / ("volume-" + name + ".json")
    path.write_text(wire)
    expected = INITIAL if readonly else UPDATED
    marker.write_bytes(INITIAL)
    lines = [line for line in run([*command, "exact", path], env).splitlines() if line.startswith("EXACT_")]
    if len(lines) != 2 or not lines[1].startswith("EXACT_RESULT 0 ") or marker.read_bytes() != expected:
        raise AssertionError(f"SDK did not complete the file/persistence control {name}: {lines}")
    raw = (lines[1].removeprefix("EXACT_RESULT 0 ") + "\n").encode()
    digest = hashlib.sha256(raw).hexdigest()
    if lines[0] != f"EXACT_STDOUT {len(raw)} {digest}":
        raise AssertionError(f"SDK stdout length or digest differs for {name}: {lines}")
    result = json.loads(raw)
    validate_observation(result, readonly, profile)
    marker.write_bytes(INITIAL)
    native = reference.run(wire, retain=False)
    fields = ("status", "exitCode", "timedOut", "stdoutBytes", "stdoutSha256", "stderrBytes")
    if (tuple(native.get(key) for key in fields) != (0, 0, False, len(raw), digest, 0)
            or marker.read_bytes() != expected or path.read_text() != wire):
        raise AssertionError(f"Pinned C disagrees on the regular file, child observation or persisted bytes for {name}")
    return {"requestSha256": hashlib.sha256(wire.encode()).hexdigest(), "sdkStdoutSha256": digest,
            "native": {key: native[key] for key in fields}, "observation": result,
            "verifiedPersistentSha256": hashlib.sha256(expected).hexdigest()}


def verify(reference, command, env, work, sandbox, profile, run):
    base = json.loads((work / "allow.json").read_text())
    with tempfile.TemporaryDirectory(prefix="mxc-volume-", dir=sandbox.parent) as owned:
        directory = Path(owned)
        directory.chmod(0o755)
        marker = directory / "document"
        marker.write_bytes(INITIAL)
        marker.chmod(0o666)
        alias = directory / "same-document"
        alias.symlink_to(marker.name)
        base["process"]["commandLine"] = network_services.command_for(
            sandbox, "ordinary-volume", PROGRAM, directory, sandbox / "volume-writable-witness")
        dotted = str(directory.parent) + "/./" + directory.name
        phases = {}
        for name, spelling, readonly in (("plain-writable", str(directory), False),
                                         ("dotted-writable", dotted, False), ("dotted-readonly", dotted, True),
                                         ("dotted-restored", dotted, False)):
            request = copy.deepcopy(base)
            request["filesystem"]["readonlyPaths" if readonly else "readwritePaths"].append(spelling)
            phases[name] = observation(reference, command, env, work, run, name, request, marker, readonly, profile)
        if (phases["dotted-writable"]["requestSha256"] != phases["dotted-restored"]["requestSha256"]
                or not os.path.samefile(marker, alias) or os.readlink(alias) != marker.name):
            raise AssertionError("The positive filesystem control or its fixed alias changed during the test")
    return {"status": "passed", "regularFileAndFixedAlias": phases}
