"""Measure the namespace grants required by MXC's Bubblewrap network supervisor."""
import hashlib
import json
import re
import socket
import subprocess

import network_services


READY = "MXC_NETWORK_NAMESPACE_READY"
REFUSAL = re.compile(
    r"unshare: (?:unshare failed|(?:write failed|failed to (?:open|write)) /proc/self/(?:uid_map|gid_map|setgroups))"
    r": (?:Operation not permitted|Permission denied)"
)
# These two diagnostic forms belong to the pinned v1.1.0 supervisor and grant probe.
SUPERVISOR_ADVICE = (". If unshare was refused, check AppArmor's kernel.apparmor_restrict_unprivileged_userns "
                     "setting and the kernel.unprivileged_userns_clone and user.max_user_namespaces limits")
PROBE_ERROR = (
    "Bubblewrap: runtimeConfig.networkProxy requires unprivileged user and network namespaces, which this host "
    "refused (unshare --user --net exited with exit status: 1). On Ubuntu 24.04+ this is usually AppArmor's "
    "'kernel.apparmor_restrict_unprivileged_userns=1': give the caller an AppArmor profile that permits userns, "
    "or clear that sysctl on an ephemeral host. Otherwise enable the namespaces (for example 'sysctl -w "
    "kernel.unprivileged_userns_clone=1', or raise 'user.max_user_namespaces' / 'user.max_net_namespaces') or "
    "omit runtimeConfig.networkProxy."
)


def measured_refusal(env):
    # v1.1.0 starts a same-UID supervisor and separately probes a private netns.
    for extra in ([], ["--net"]):
        flags = ["--user", "--map-current-user", "--keep-caps", *extra]
        result = subprocess.run(["unshare", *flags, "--", "sh", "-c", f"printf %s {READY}"],
                                env=dict(env, LC_ALL="C"), capture_output=True, text=True, timeout=15)
        if result.returncode == 0 and result.stdout == READY:
            continue
        diagnostic = result.stderr.strip()
        if result.returncode != 1 or result.stdout or not REFUSAL.fullmatch(diagnostic):
            raise RuntimeError(f"Unexpected unshare probe result for {flags}: "
                               f"{result.returncode}, {result.stdout!r}, {diagnostic!r}")
        return {"flags": flags, "exit": result.returncode, "diagnostic": diagnostic}
    return None


def confirm_refusal(sdk_output, native):
    detail = native.get("nativeDetail", {}).get("message", "")
    # The advisory about possible kernel settings also appears for unrelated errors.
    # Require the actual util-linux denial and the identical native setup observation.
    startup = "Bubblewrap: user namespace startup exited during startup (exit status: 1): stderr: "
    supervisor_denial = (detail.startswith(startup) and detail.endswith(SUPERVISOR_ADVICE)
                         and REFUSAL.fullmatch(detail[len(startup):-len(SUPERVISOR_ADVICE)]))
    if (not (supervisor_denial or detail == PROBE_ERROR) or native.get("status") != 12 or native.get("exitCode") is not None
            or sdk_output.splitlines() != ["EXACT_SETUP 12 " + detail.replace("\n", " ")]):
        raise AssertionError("The SDK and C did not confirm the measured network namespace prerequisite: "
                             f"{sdk_output!r}, {native!r}")
    return detail


def permission(reference, command, env, work, run):
    probe = measured_refusal(env)
    if probe is None:
        return None
    # Confirm the failed system grant on the actual SDK and the same upstream C request.
    request = network_services.network_request(work)
    request["process"]["commandLine"] = "/usr/bin/true"
    request["network"] = {"egress": {"default": "deny"}, "ingress": {"default": "deny", "hostLoopback": "deny"}}
    with socket.socket() as endpoint:
        endpoint.bind(("127.0.0.1", 0))
        endpoint.listen()
        request["runtimeConfig"] = {"networkProxy": "http://127.0.0.1:" + str(endpoint.getsockname()[1])}
        path = work / "namespace-permission.json"
        path.write_text(json.dumps(request))
        sdk = run([*command, "exact", path], env)
        native = reference.run(path.read_text(), retain=False)
    message = confirm_refusal(sdk, native)
    return {"status": "blocked", "category": "permission", "reason": probe["diagnostic"],
            "namespaceProbe": probe, "nativeStatus": 12, "nativeMessage": message,
            "requestSha256": hashlib.sha256(path.read_bytes()).hexdigest()}
