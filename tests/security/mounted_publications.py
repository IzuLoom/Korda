"""Compare ordinary version selection across two explicitly mounted, readable directories."""
import errno
import hashlib
import json
from pathlib import Path
import tempfile

import network_services


# The guest selects between two published files after its mounts have been established.
READER = r"""import errno, json, os, sys
from pathlib import Path

catalog, scratch = map(Path, sys.argv[1:])
drafts = catalog / "drafts"
paths = {"published": catalog, "draft": drafts}
mountinfo = Path("/proc/self/mountinfo").read_bytes().splitlines()

def locate_mount(directory):
    name = os.fsencode(directory)
    for byte in (92, 32, 9, 10):
        name = name.replace(bytes([byte]), bytes([92]) + format(byte, "03o").encode())
    matches = [row.split() for row in mountinfo if row.split()[4] == name]
    if len(matches) != 1:
        raise AssertionError(f"Expected one explicit mount at {directory}, got {len(matches)}")
    fields = matches[0]
    return int(fields[0]), int(fields[1]), b"ro" in fields[5].split(b",")

catalog_id, _, catalog_ro = locate_mount(catalog)
draft_id, draft_parent, draft_ro = locate_mount(drafts)
if catalog_id == draft_id or draft_parent != catalog_id:
    raise AssertionError("The draft directory must be a child mount of the catalog")
mounts = {"published": catalog_id, "draft": draft_id}
alias = scratch / "selected-version"
staged = scratch / "next-version"
selections = []
try:
    for version in ("published", "draft", "published"):
        target = paths[version] / "revision"
        staged.symlink_to(target)
        staged.replace(alias)
        with alias.open("rb") as stream:
            payload = stream.read().decode("ascii")
            readonly = bool(os.fstatvfs(stream.fileno()).f_flag & os.ST_RDONLY)
            info = Path(f"/proc/self/fdinfo/{stream.fileno()}").read_text().splitlines()
            ids = [int(line.split()[1]) for line in info if line.startswith("mnt_id:")]
        if ids != [mounts[version]] or payload != version or alias.readlink() != target:
            raise AssertionError("The selected version did not resolve to its declared mount and contents")
        selections.append([payload, readonly])
finally:
    alias.unlink(missing_ok=True)
    staged.unlink(missing_ok=True)

def direct_write(directory, content):
    try:
        (directory / "write-control").write_bytes(content)
    except OSError as error:
        if error.errno != errno.EROFS:
            raise
        return error.errno
    return 0

writes = [direct_write(drafts, b"first"), direct_write(catalog, b"readonly-control"),
          direct_write(drafts, b"restored")]
print(json.dumps({"nestedMount": True, "mountReadOnly": [catalog_ro, draft_ro],
                  "aliasSelections": selections, "directWriteErrnos": writes}, sort_keys=True))
"""


def check_persisted(catalog, drafts, profile, engine):
    if ((catalog / "write-control").read_bytes() != b"initial"
            or (drafts / "write-control").read_bytes() != b"restored"):
        raise AssertionError(f"{profile} {engine} did not preserve the on-disk mount controls")


def verify(reference, command, env, work, sandbox, profile, run):
    expected = {"nestedMount": True, "mountReadOnly": [True, False],
                "aliasSelections": [["published", True], ["draft", False], ["published", True]],
                "directWriteErrnos": [0, errno.EROFS, 0]}
    payload = (json.dumps(expected, sort_keys=True) + "\n").encode()
    digest = hashlib.sha256(payload).hexdigest()
    with tempfile.TemporaryDirectory(prefix="mxc-catalog-", dir=sandbox.parent) as owned:
        catalog = Path(owned)
        catalog.chmod(0o755)
        drafts = catalog / "drafts"
        drafts.mkdir()
        drafts.chmod(0o755)
        for directory, revision in ((catalog, "published"), (drafts, "draft")):
            file = directory / "revision"
            file.write_text(revision)
            file.chmod(0o644)
            marker = directory / "write-control"
            marker.write_bytes(b"initial")
            marker.chmod(0o666)
        request = network_services.network_request(work)
        request["filesystem"]["readonlyPaths"].append(str(catalog))
        request["filesystem"]["readwritePaths"].append(str(drafts))
        request["process"]["commandLine"] = network_services.command_for(
            sandbox, "mounted-versions", READER, catalog, sandbox)
        wire = json.dumps(request)
        spec = work / "mounted-versions.json"
        spec.write_text(wire)
        sdk = [line for line in run([*command, "exact", spec], env).splitlines() if line.startswith("EXACT_")]
        if sdk != [f"EXACT_STDOUT {len(payload)} {digest}", "EXACT_RESULT 0 " + payload.decode().strip()]:
            raise AssertionError(f"{profile} SDK mounted version observations differed: {sdk}")
        observed = json.loads(sdk[1].removeprefix("EXACT_RESULT 0 "))
        check_persisted(catalog, drafts, profile, "SDK")
        (drafts / "write-control").write_bytes(b"initial")
        native = reference.run(wire, retain=False)
        fields = ("status", "exitCode", "timedOut", "stdoutBytes", "stdoutSha256", "stderrBytes")
        if tuple(native.get(key) for key in fields) != (0, 0, False, len(payload), digest, 0):
            raise AssertionError(f"{profile} pinned C mounted version observations differed: {native}")
        check_persisted(catalog, drafts, profile, "pinned C")
    return {"status": "passed", "requestSha256": hashlib.sha256(wire.encode()).hexdigest(),
            "sdkStdoutSha256": digest, "native": {key: native[key] for key in fields},
            "mountedBoundary": {"status": "passed", "nestedMount": observed["nestedMount"],
                                "mountReadOnly": observed["mountReadOnly"],
                                "directWriteErrnos": observed["directWriteErrnos"]},
            "aliasUpdates": {"status": "passed", "aliasSelections": observed["aliasSelections"]}}
