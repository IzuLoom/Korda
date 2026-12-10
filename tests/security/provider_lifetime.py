"""Observe a test-owned Bubblewrap provider with a bounded lifetime after readiness."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import secrets
import shlex
import shutil
import sys
import time

import network_services

LIFETIME = 6
WORKLOAD_WAIT = 10
CLIENT = """import fcntl, http.client, os, pathlib, sys, time, urllib.parse
proxy = urllib.parse.urlsplit(os.environ['HTTP_PROXY'])
connection = http.client.HTTPConnection(proxy.hostname, proxy.port, timeout=3)
try:
    connection.request('GET', sys.argv[1])
    response = connection.getresponse()
    assert response.status == 200 and response.read(128) == b'korda-mxc-public-security-control\\n'
finally:
    connection.close()
with open(sys.argv[5], 'r+b') as lifetime:
    fcntl.flock(lifetime, fcntl.LOCK_EX)
    pathlib.Path(sys.argv[2]).write_text(str(time.monotonic_ns()))
    time.sleep(int(sys.argv[4]))
    pathlib.Path(sys.argv[3]).write_text('done')
    print('korda-mxc-public-security-control')
"""


def native_observation(library, request):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "integration/parity"))
    from upstream import Reference
    try:
        return Reference(library).run(request.read_text(), retain=False)
    except RuntimeError as failure:
        for stage in ("poll", "finalization"):
            if str(failure) == f"Reference native {stage} failed: 12":
                return {"runtimeStatus": 12, "stage": stage}
        raise


def bounded_tools(directory, provider, timeout):
    directory.mkdir(mode=0o700)
    program = shlex.quote(str(Path(provider).resolve(strict=True)))
    clock = shlex.quote(str(Path(timeout).resolve(strict=True)))
    wrapper = directory / "slirp4netns"
    wrapper.write_text(f"""#!/bin/sh
case "$1" in
  --version|--help|-v|-h) exec {program} "$@" ;;
esac
{clock} --foreground {LIFETIME} {program} "$@"
status=$?
printf '%s\\n' "$status" > "$MXC_TEST_PROVIDER_EXIT"
exit "$status"
""")
    wrapper.chmod(0o700)


def verify_observation(api, result, bounded):
    digest = hashlib.sha256(network_services.MARKER).hexdigest()
    if api == "sdk":
        expected = (["EXACT_SETUP 12"] if bounded else
                    [f"EXACT_STDOUT {len(network_services.MARKER)} {digest}", "EXACT_RESULT 0 " + network_services.MARKER.decode().strip()])
        valid = result == expected
    elif bounded:
        valid = result.get("runtimeStatus") == 12 and result.get("stage") in ("poll", "finalization")
    else:
        valid = (result["status"], result.get("exitCode"), result.get("timedOut"), result.get("stdoutBytes"),
                 result.get("stdoutSha256")) == (0, 0, False, len(network_services.MARKER), digest)
    if not valid:
        raise AssertionError(f"Unexpected {api} provider-lifetime result: {result}")


def completed_workload(lease, done, bounded):
    with lease.open("r+b") as witness:
        # The child holds this inode from before readiness until its final action.
        fcntl.flock(witness, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if done.exists():
            if bounded or done.read_text() != "done":
                raise AssertionError("Unexpected workload completion marker")
            return True
        if not bounded:
            raise AssertionError("The ordinary workload did not complete")
        return False


def check(reference, command, env, work, sandbox, run):
    provider = shutil.which("slirp4netns", path=env["PATH"])
    clock = shutil.which("timeout", path=env["PATH"])
    if not provider or not clock:
        return {"status": "blocked", "reason": "Provider lifetime requires the real slirp4netns and timeout executables"}
    directory = work / "provider-lifetime"
    directory.mkdir()
    tools = directory / "tools"
    bounded_tools(tools, provider, clock)
    actual_exit = directory / "provider-exit"
    ready = sandbox / "provider-ready"
    done = sandbox / "provider-done"
    lease = sandbox / "provider-active"
    lease.touch()
    uri = "http://korda-mxc-owned.invalid/" + secrets.token_hex(16)
    request = network_services.network_request(work)
    request["process"]["commandLine"] = network_services.command_for(sandbox, "provider-client", CLIENT, uri, ready, done, WORKLOAD_WAIT, lease)
    request["process"]["timeout"] = 40_000
    request["network"] = {"egress": {"default": "deny"}, "ingress": {"default": "deny", "hostLoopback": "deny"}}
    observations = {}
    visits = []
    with network_services.marker_proxy(uri, visits) as port:
        request["runtimeConfig"] = {"networkProxy": f"http://127.0.0.1:{port}"}
        document = json.dumps(request)
        spec = directory / "request.json"
        spec.write_text(document)
        for label in ("ordinary", "bounded", "restored"):
            bounded = label == "bounded"
            environment = (dict(env, PATH=str(tools) + os.pathsep + env["PATH"], MXC_TEST_PROVIDER_EXIT=str(actual_exit))
                           if bounded else env)
            observations[label] = {}
            for api in ("sdk", "native"):
                for marker in (ready, done, actual_exit):
                    marker.unlink(missing_ok=True)
                before = len(visits)
                start = time.monotonic_ns()
                if api == "sdk":
                    result = [line.rstrip() for line in run([*command, "exact", spec], environment).splitlines()
                              if line.startswith("EXACT_")]
                else:
                    result = json.loads(run([sys.executable, __file__, reference.native._name, spec], environment))
                verify_observation(api, result, bounded)
                observed = int(ready.read_text())
                if not start <= observed <= time.monotonic_ns() or len(visits) - before != 1:
                    raise AssertionError(f"{label}/{api} lacks confirmed workload readiness and an owned proxy reply")
                status = int(actual_exit.read_text()) if actual_exit.is_file() else None
                if status != (124 if bounded else None):
                    raise AssertionError(f"{label}/{api} unexpected bounded provider exit: {status}")
                if bounded:
                    # Wait beyond the workload's own completion time to observe its final marker.
                    time.sleep(max(0, (observed - time.monotonic_ns()) / 1e9 + WORKLOAD_WAIT + 1))
                completed = completed_workload(lease, done, bounded)
                if len(visits) - before != 1 or spec.read_text() != document:
                    raise AssertionError(f"{label}/{api} proxy observation or request identity differs")
                observations[label][api] = {"result": result, "workloadReady": True, "workloadCompleted": completed,
                                             "ownedProxyReplies": len(visits) - before, "boundedProviderExit": status,
                                             "workloadLockReleased": True}
    return {"status": "passed", "requestSha256": hashlib.sha256(document.encode()).hexdigest(),
            "providerSha256": hashlib.sha256(Path(provider).read_bytes()).hexdigest(),
            "dependencyLifetimeSeconds": LIFETIME, "observations": observations}


if __name__ == "__main__":
    print(json.dumps(native_observation(Path(sys.argv[1]), Path(sys.argv[2]))))
