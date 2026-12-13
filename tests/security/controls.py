"""Versioned UI dispositions and ordinary local-address TCP policy controls."""
import contextlib
import copy
import hashlib
import ipaddress
import json
import os
import re
import secrets
import shlex
import shutil
import socketserver
import stat
import subprocess
import threading
from pathlib import Path

import firewall_tool
import network_services
import network_namespace
import provider_lifetime

MARKER = b"korda-mxc-public-security-control\n"
VERSIONS = ("0.9.0-alpha", "1.0.0", "1.1.0-alpha")
UI = {
    "present": {},
    "disable-true": {"disable": True}, "disable-false": {"disable": False},
    "injection-true": {"injection": True}, "injection-false": {"injection": False},
    **{"clipboard-" + v: {"clipboard": v} for v in ("none", "read", "write", "all")},
}


class MissingNetworkFixture(Exception):
    """This host cannot provide a private, locally bound TCP marker."""


def verify_ui_rows(command, env, directory, requests, run, reference=None):
    confirmed, failures = [], {}
    for name, request in requests.items():
        path = directory / name
        path.write_text(json.dumps(request))
        observations = {}
        try:
            stdout = run([*command, "schema", path], env)
            if "SCHEMA_VERIFIED " + name not in stdout.splitlines():
                raise AssertionError("Missing SDK UI result")
        except (AssertionError, OSError, RuntimeError, subprocess.SubprocessError) as error:
            observations["sdk"] = str(error)
        if reference is not None:
            try:
                actual = reference.run(path.read_text(), retain=False)
                if (actual["status"], actual.get("exitCode"), actual.get("timedOut"), actual.get("stdoutSha256")) != (
                        0, 0, False, hashlib.sha256(MARKER).hexdigest()):
                    raise AssertionError("Pinned upstream UI result: " + str(actual))
            except (AssertionError, OSError, RuntimeError, subprocess.SubprocessError) as error:
                observations["upstream"] = str(error)
        if observations:
            failures[name] = observations
        else:
            confirmed.append(name)
    return {"status": "failed" if failures else "passed", "verified": sorted(confirmed), "failures": failures}


def hosted_ui_preflight(command, env, work, run):
    directory = work / "preflight-ui"
    directory.mkdir()
    requests = {f"{version}-{name}.json": {"version": version, "process": {"commandLine": "/usr/bin/true"},
                                         "containment": "bubblewrap", "ui": ui}
                for version in VERSIONS for name, ui in UI.items()}
    return verify_ui_rows(command, env, directory, requests, run)


def ui_controls(reference, command, env, work, run):
    directory = work / "schemas"
    directory.mkdir()
    original = json.loads((work / "allow.json").read_text())
    requests = {}
    for version in VERSIONS:
        for name, ui in {"control": None, **UI}.items():
            data = dict(original, version=version)
            if ui is not None:
                data["ui"] = ui
            requests[f"{version}-{name}.json"] = data
    return verify_ui_rows(command, env, directory, requests, run, reference)


def filesystem_controls(reference, command, env, work, sandbox, run):
    """Compare actual in-place writes when the same existing directory is read-only or writable."""
    data = json.loads((work / "allow.json").read_text())
    public_file = sandbox / "ordinary-write.txt"
    initial = b"unchanged public fixture\n"
    changed = b"updated by the isolated process\n"
    public_file.write_bytes(initial)
    public_file.chmod(0o666)
    code = """import errno, sys
try:
    with open(sys.argv[1], 'wb') as stream:
        stream.write(b'updated by the isolated process\\n')
except OSError as error:
    if error.errno in (errno.EACCES, errno.EPERM, errno.EROFS):
        sys.exit(17)
    raise
"""
    script = sandbox / "ordinary-write.py"
    script.write_text(code)
    script.chmod(0o644)
    data["process"]["commandLine"] = shlex.join(["/usr/bin/python3", str(script), str(public_file)])
    outcomes = []
    for name, expected in (("readwrite", 0), ("readonly", 17), ("readwrite-after", 0)):
        request = copy.deepcopy(data)
        if name == "readonly":
            mounts = request["filesystem"]
            mounts["readwritePaths"].remove(str(sandbox))
            mounts["readonlyPaths"].append(str(sandbox))
        path = work / (name + ".json")
        path.write_text(json.dumps(request))
        expected_content = initial if name == "readonly" else changed
        public_file.write_bytes(initial)
        output = run([*command, "exact", path], env)
        if f"EXACT_RESULT {expected}" not in [line.rstrip() for line in output.splitlines()] or public_file.read_bytes() != expected_content:
            raise AssertionError("SDK ordinary file write outcome differs for " + name + ": " + output)
        public_file.write_bytes(initial)
        native = reference.run(path.read_text(), retain=False)
        if ((native["status"], native.get("exitCode"), native.get("timedOut"), native.get("stdoutBytes"))
                != (0, expected, False, 0) or public_file.read_bytes() != expected_content):
            raise AssertionError("Native ordinary file write outcome differs for " + name + ": " + str(native))
        outcomes.append(expected)
    return {"status": "passed", "readwriteReadonlyReadwrite": outcomes, "matchedHostContents": True}


def sibling_visibility(reference, command, env, work, sandbox, run):
    sibling = sandbox.parent / "public-sibling"
    sibling.mkdir()
    sibling.chmod(0o755)
    marker = sibling / "marker"
    marker.write_bytes(MARKER)
    marker.chmod(0o644)
    base = json.loads((work / "allow.json").read_text())
    base["process"]["commandLine"] = network_services.command_for(sandbox, "read-sibling", """import sys
try:
    with open(sys.argv[1], 'rb') as stream:
        content = stream.read()
except (FileNotFoundError, PermissionError):
    sys.exit(17)
sys.stdout.buffer.write(content)
""", marker)
    for case, code in (("granted", 0), ("ungranted", 17), ("restored", 0)):
        request = copy.deepcopy(base)
        if case != "ungranted":
            request["filesystem"]["readonlyPaths"].append(str(sibling))
        path = work / ("sibling-" + case + ".json")
        path.write_text(json.dumps(request))
        output = run([*command, "exact", path], env)
        native = reference.run(path.read_text(), retain=False)
        payload = MARKER if code == 0 else b""
        digest = hashlib.sha256(payload).hexdigest()
        if (f"EXACT_STDOUT {len(payload)} {digest}" not in output.splitlines()
                or f"EXACT_RESULT {code} {payload.decode().strip()}".rstrip() not in [line.rstrip() for line in output.splitlines()]
                or (native["status"], native.get("exitCode"), native.get("timedOut"), native.get("stdoutBytes"),
                    native.get("stdoutSha256")) != (0, code, False, len(payload), digest)):
            raise AssertionError(f"Sibling grant {case} differs: SDK={output.strip()}, native={native}")
    return {"status": "passed", "grantedUngrantedRestored": [0, 17, 0]}


def missing_readonly_target(reference, command, env, work, sandbox, profile, run):
    if profile != "bubblewrap":
        return {"status": "not_applicable", "reason": "C04 specifies the missing-target overlay for Bubblewrap"}
    binary = shutil.which("bwrap", path=env["PATH"])
    version = subprocess.run([binary, "--version"], check=True, capture_output=True, text=True, timeout=5).stdout.strip()
    match = re.fullmatch(r"bubblewrap (\d+)\.(\d+)\.(\d+)(?:[-+].+)?", version)
    if not match:
        raise AssertionError("Unrecognized Bubblewrap version: " + version)
    if tuple(map(int, match.groups())) < (0, 11, 0):
        return {"status": "blocked", "reason": "Missing-target overlay requires Bubblewrap 0.11.0+", "version": version}
    if os.stat(binary).st_mode & stat.S_ISUID:
        return {"status": "blocked", "reason": "Missing-target overlay requires a non-setuid Bubblewrap", "version": version}
    root = sandbox / "static-readonly"
    root.mkdir()
    (root / "sibling").write_bytes(MARKER)
    target = root / "absent"
    base = json.loads((work / "allow.json").read_text())
    base["filesystem"]["readonlyPaths"].append(str(root))
    base["process"]["commandLine"] = network_services.command_for(sandbox, "observe-overlay", """from pathlib import Path
import os, sys
root = Path(sys.argv[1])
if (root / 'sibling').read_bytes() != b'korda-mxc-public-security-control\\n':
    sys.exit(31)
target = root / 'absent'
if not target.exists():
    print('ABSENT')
elif target.is_dir() and not any(target.iterdir()) and os.statvfs(target).f_flag & os.ST_RDONLY:
    print('MASKED')
else:
    sys.exit(32)
""", root)
    outcomes = []
    for case, expected in (("plain", "ABSENT"), ("deny", "MASKED"), ("restored", "ABSENT")):
        request = copy.deepcopy(base)
        if case == "deny":
            request["filesystem"]["deniedPaths"] = [str(target)]
        path = work / ("missing-readonly-" + case + ".json")
        path.write_text(json.dumps(request))
        output = run([*command, "exact", path], env)
        if target.exists():
            raise AssertionError("The SDK changed the absent host fixture path")
        native = reference.run(path.read_text(), retain=False)
        payload = (expected + "\n").encode()
        digest = hashlib.sha256(payload).hexdigest()
        if (target.exists() or f"EXACT_RESULT 0 {expected}" not in output.splitlines()
                or f"EXACT_STDOUT {len(payload)} {digest}" not in output.splitlines()
                or (native["status"], native.get("exitCode"), native.get("timedOut"), native.get("stdoutBytes"),
                    native.get("stdoutSha256")) != (0, 0, False, len(payload), digest)):
            raise AssertionError(f"Missing-readonly target disagrees on {case}: SDK={output.strip()}, native={native}")
        outcomes.append(expected)
    return {"status": "passed", "version": version, "states": outcomes, "hostTargetStayedAbsent": True}


def local_address():
    if not shutil.which("ip"):
        raise MissingNetworkFixture("iproute2 is unavailable for selecting the local test address")
    interfaces = json.loads(subprocess.check_output(["ip", "-j", "-4", "addr", "show", "scope", "global"], text=True))
    private = [ipaddress.ip_network(cidr) for cidr in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")]
    for interface in interfaces:
        for item in interface["addr_info"]:
            address = ipaddress.ip_address(item["local"])
            if any(address in network for network in private):
                return str(address)
    raise MissingNetworkFixture("No local RFC 1918 IPv4 address for the private TCP marker service")


@contextlib.contextmanager
def marker_service(*, accepts=None):
    address = local_address()
    nonce = secrets.token_hex(16)
    visits = []
    class MarkerService(socketserver.BaseRequestHandler):
        def handle(self):
            if accepts is not None:
                accepts.append(True)
            self.request.settimeout(2)
            try:
                with self.request.makefile("rb") as stream:
                    if stream.readline(65) == (nonce + "\n").encode():
                        visits.append(True)
                        self.request.sendall(MARKER)
            except (ConnectionError, TimeoutError):
                pass
    with socketserver.TCPServer((address, 0), MarkerService) as server:
        worker = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05}, daemon=True)
        worker.start()
        try:
            yield address, server.server_address[1], nonce, visits
        finally:
            server.shutdown()
            worker.join()


def network_controls(reference, command, env, work, sandbox, profile, run):
    args = (reference, command, env, work, sandbox)
    cases = {}
    blocker = None
    ingress_available = True
    if profile == "lxc-unprivileged" and os.geteuid() != 0:
        blocker = {"status": "blocked", "reason": "C04 requires host root for LXC network configuration",
                   "category": "permission", "effectiveUid": os.geteuid()}
        ingress_available = False
    if profile == "bubblewrap":
        required = ("bwrap", "slirp4netns", "unshare", "nsenter", "ip", "iptables", "ip6tables",
                    "iptables-restore", "ip6tables-restore")
        missing = [name for name in required if not shutil.which(name, path=env["PATH"])]
        if missing:
            blocker = {"status": "blocked", "reason": "Required Bubblewrap network tools unavailable", "tools": missing}
            ingress_available = "bwrap" not in missing
        else:
            try:
                blocker = network_namespace.permission(reference, command, env, work, run)
                if blocker is not None:
                    cases["namespaceGrant"] = blocker
            except (AssertionError, OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
                cases["namespaceGrant"] = {"status": "failed", "reason": str(error)}
    operations = []
    if ingress_available:
        operations.append(("ingress", lambda: network_services.ingress_controls(*args, profile, run)))
    if blocker is None:
        operations.extend([
            ("tcp", lambda: tcp_control(*args, profile, run, "tcp")),
            ("cidr", lambda: tcp_control(*args, profile, run, "cidr")),
            ("portRange", lambda: tcp_control(*args, profile, run, "portRange")),
            ("dns", lambda: network_services.dns(*args, address=local_address(), run=run)),
            ("proxy", lambda: network_services.proxy(*args, run=run, origin_control=lambda policy:
                    proxy_origin(*args, policy, run))),
            ("missingFirewallTool", lambda: firewall_tool.check(*args, run, profile)),
        ])
        if profile == "bubblewrap":
            operations.append(("providerLifetime", lambda: provider_lifetime.check(*args, run)))
    else:
        deferred = {key: blocker[key] for key in ("status", "category", "reason") if key in blocker}
        if not ingress_available:
            cases["ingress"] = dict(deferred)
        for case in ("tcp", "cidr", "portRange", "dns", "missingFirewallTool"):
            cases[case] = dict(deferred)
        cases["proxy"] = {**deferred, "ordinaryOrigin": dict(deferred), "proxyStillWorking": dict(deferred)}
        if profile == "bubblewrap":
            cases["providerLifetime"] = dict(deferred)
            if not shutil.which("timeout", path=env["PATH"]):
                cases["providerLifetime"] = {"status": "blocked", "reason": "Provider lifetime requires timeout"}
            if not Path("/dev/net/tun").exists():
                cases["missingFirewallTool"] = {"status": "blocked", "reason": "Private firewall fixture needs /dev/net/tun"}
        operations.append(("mixedProxyConfiguration", lambda: network_services.mixed_proxy_control(reference, command, env, work, run)))
    for name, operation in operations:
        try:
            cases[name] = operation()
        except MissingNetworkFixture as error:
            cases[name] = {"status": "blocked", "reason": str(error)}
        except (AssertionError, OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            cases[name] = {"status": "failed", "reason": str(error)}
    statuses = {value["status"] for value in cases.values()}
    status = "failed" if "failed" in statuses else "blocked" if "blocked" in statuses else "passed"
    result = {"status": status, **cases}
    if blocker is not None:
        result.update({key: blocker[key] for key in ("reason", "effectiveUid", "tools") if key in blocker})
    if status == "blocked" and all(case.get("category") == "permission" for case in cases.values() if case["status"] == "blocked"):
        result["category"] = "permission"
    return result


def tcp_policies(address, port, family):
    host = {"cidr": address + "/32"}
    tcp = {"protocol": "tcp", "port": port}

    def allow(peer, ports):
        return {"default": "deny", "allow": [{"to": [peer], "ports": [ports]}]}

    if family == "tcp":
        granted = allow(host, tcp)
        return [("allow", granted, 0), ("deny", dict(granted, deny=granted["allow"]), 9),
                ("allow-after", granted, 0)]
    if family == "cidr":
        network = ipaddress.ip_network(address + "/31", strict=False)
        other = next(ip for ip in network if str(ip) != address)
        granted = allow({"cidr": str(network), "except": [str(other) + "/32"]}, tcp)
        denied = allow({"cidr": str(network), "except": [address + "/32"]}, tcp)
        return [("neighbor-excluded", granted, 0), ("listener-excluded", denied, 9),
                ("listener-restored", granted, 0)]
    if family != "portRange":
        raise ValueError("Unknown TCP policy family: " + family)
    if not 2 < port < 65534:
        raise MissingNetworkFixture(f"Ephemeral port {port} needs two neighbors on both sides for this control")
    cases = []
    for endpoint, start, end, shift in (("first", port, port + 1, 1), ("last", port - 1, port, -1)):
        granted = allow(host, {"protocol": "tcp", "port": start, "endPort": end})
        denied = allow(host, {"protocol": "tcp", "port": start + shift, "endPort": end + shift})
        cases.extend([(endpoint + "-included", granted, 0), (endpoint + "-outside", denied, 9),
                      (endpoint + "-restored", granted, 0)])
    return cases


def tcp_program(sandbox, address, port, nonce):
    code = """import socket,sys
try:
    with socket.create_connection((sys.argv[1],int(sys.argv[2])),2) as sock:
        sock.sendall((sys.argv[3]+chr(10)).encode())
        with sock.makefile("rb") as response:
            line=response.readline(128)
except (ConnectionRefusedError,TimeoutError,OSError):
    sys.exit(9)
sys.stdout.buffer.write(line)
"""
    return network_services.command_for(sandbox, "local-tcp", code, address, port, nonce)


def proxy_origin(reference, command, env, work, sandbox, proxy_policy, run):
    """Apply the proxy-only configuration to the same successful private TCP client."""
    accepts = []
    with marker_service(accepts=accepts) as (address, port, nonce, visits):
        direct = network_services.network_request(work)
        direct["process"]["commandLine"] = tcp_program(sandbox, address, port, nonce)
        rule = {"to": [{"cidr": address + "/32"}], "ports": [{"protocol": "tcp", "port": port}]}
        direct["network"] = {"egress": {"default": "deny", "allow": [rule]},
                             "ingress": {"default": "deny", "hostLoopback": "deny"}}
        proxy_only = copy.deepcopy(direct)
        proxy_only["network"] = copy.deepcopy(proxy_policy["network"])
        proxy_only["runtimeConfig"] = copy.deepcopy(proxy_policy["runtimeConfig"])
        results = {}
        for name, document, expected in (("direct-allowed", direct, 0), ("proxy-only", proxy_only, 9),
                                         ("direct-restored", direct, 0)):
            results[name] = network_services.compare(reference, command, env, work, run, "origin-" + name,
                                                      document, expected, visits, accepts=accepts)
        return {"status": "passed", "address": address, "port": port, "phases": results}


def tcp_control(reference, command, env, work, sandbox, profile, run, family):
    with marker_service() as (address, port, nonce, visits):
        program = tcp_program(sandbox, address, port, nonce)
        data = network_services.network_request(work)
        data["process"]["commandLine"] = program
        data["network"] = {"ingress": {"default": "deny", "hostLoopback": "deny"}}
        observations = {}
        policies = {}
        for name, egress, expected in tcp_policies(address, port, family):
            policies[name] = egress
            data["network"]["egress"] = egress
            network_services.compare(reference, command, env, work, run, f"network-{profile}-{family}-{name}",
                                     data, expected, visits)
            observations[name] = expected
        result = {"status": "passed", "listenerAddress": address, "port": port, "egressPolicies": policies,
                  "outcomes": observations, "matchedServerConnections": len(visits)}
        if family == "tcp":
            result["allowDenyAllow"] = list(observations.values())
        return result
