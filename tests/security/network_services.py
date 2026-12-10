"""Ordinary local DNS and proxy clients with matching Java and pinned-C observations."""
import contextlib
import copy
import errno
import hashlib
import json
import secrets
import shlex
import socketserver
import struct
import threading

MARKER = b"korda-mxc-public-security-control\n"


@contextlib.contextmanager
def serving(server):
    thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05}, daemon=True)
    thread.start()
    try:
        yield
    finally:
        server.shutdown()
        thread.join()


def command_for(sandbox, name, program, *arguments):
    file = sandbox / (name + ".py")
    file.write_text(program)
    file.chmod(0o644)
    return shlex.join(["/usr/bin/python3", str(file), *map(str, arguments)])


def network_request(work):
    request = json.loads((work / "allow.json").read_text())
    # The workload and its script already have a private working directory.
    # In particular, an LXC guest must retain its own network configuration.
    runtime_paths = {"/usr", "/bin", "/lib", "/lib64", "/sbin"}
    fs = request["filesystem"]
    fs["readonlyPaths"] = [path for path in fs["readonlyPaths"] if path in runtime_paths]
    return request


def compare(reference, command, env, work, run, label, request, expected, visits, *, accepts=None):
    file = work / (label + ".json")
    document = json.dumps(request)
    file.write_text(document)
    count = len(visits)
    accepted_before = len(accepts) if accepts is not None else 0
    out = run([*command, "exact", file], env)
    sdk_visits = len(visits) - count
    accepted_after_sdk = len(accepts) if accepts is not None else 0
    direct = reference.run(file.read_text(), retain=False)
    payload = MARKER if expected == 0 else b""
    digest = hashlib.sha256(payload).hexdigest()
    result = next((line.rstrip() for line in out.splitlines() if line.startswith("EXACT_RESULT ")), None)
    raw = next((line for line in out.splitlines() if line.startswith("EXACT_STDOUT ")), None)
    setup = next((line for line in out.splitlines() if line.startswith("EXACT_SETUP ")), None)
    observation = {"sdkResult": result, "sdkRawStdout": raw, "sdkSetup": setup, "nativeStatus": direct["status"],
                   "nativeExit": direct.get("exitCode"), "nativeTimedOut": direct.get("timedOut"),
                   "nativeStdoutBytes": direct.get("stdoutBytes"), "nativeStdoutSha256": direct.get("stdoutSha256"),
                   "sdkMatchingConnections": sdk_visits, "nativeMatchingConnections": len(visits) - count - sdk_visits}
    calls = 1 if expected == 0 else 0
    expected_observation = {"sdkResult": f"EXACT_RESULT {expected} {payload.decode().strip()}".rstrip(),
                            "sdkRawStdout": f"EXACT_STDOUT {len(payload)} {digest}", "sdkSetup": None,
                            "nativeStatus": 0, "nativeExit": expected, "nativeTimedOut": False,
                            "nativeStdoutBytes": len(payload), "nativeStdoutSha256": digest,
                            "sdkMatchingConnections": calls, "nativeMatchingConnections": calls}
    if accepts is not None:
        observation.update(sdkAcceptedConnections=accepted_after_sdk - accepted_before,
                           nativeAcceptedConnections=len(accepts) - accepted_after_sdk)
        expected_observation.update(sdkAcceptedConnections=calls, nativeAcceptedConnections=calls)
    if observation != expected_observation:
        raise AssertionError(f"{label} differs from the expected isolated result: {json.dumps(observation)}")
    if file.read_text() != document:
        raise AssertionError("Serialized control request changed while executing " + label)
    return {**observation, "requestSha256": hashlib.sha256(document.encode()).hexdigest()}


def ingress_controls(reference, command, env, work, sandbox, profile, run):
    request = network_request(work)
    marker = sandbox / "ingress-control-marker"
    request["process"]["commandLine"] = shlex.join(["/usr/bin/touch", str(marker)])
    restrictive = {"default": "deny", "hostLoopback": "deny"}
    request["network"] = {"egress": {"default": "deny"}, "ingress": restrictive}
    empty = hashlib.sha256(b"").hexdigest()
    results = {}
    for case, field in (("restrictive", None), ("default", "default"), ("restored", None),
                        ("hostLoopback", "hostLoopback"), ("restoredAgain", None)):
        request["network"]["ingress"] = dict(restrictive, **{field: "allow"}) if field else restrictive
        document = json.dumps(request)
        file = work / ("ingress-" + case + ".json")
        file.write_text(document)
        marker.unlink(missing_ok=True)
        output = run([*command, "exact", file], env)
        sdk_lines = [line.rstrip() for line in output.splitlines() if line.startswith("EXACT_")]
        sdk_touched = marker.exists()
        marker.unlink(missing_ok=True)
        native = reference.run(document, retain=False)
        native_touched = marker.exists()
        marker.unlink(missing_ok=True)
        diagnostic = native.get("nativeDetail", {}).get("message", "")
        if field:
            name = "network.ingress." + field
            expected = (f"Bubblewrap: {name}='allow' is not supported." if profile == "bubblewrap"
                        else f"Inbound network policy error: {name} asks for permissive inbound, which is not yet implemented for the LXC firewall path.")
            valid = (native["status"] == 12 and diagnostic.startswith(expected)
                     and sdk_lines == ["EXACT_SETUP 12 " + diagnostic])
        else:
            valid = (native["status"] == 0 and native.get("exitCode") == 0 and native.get("timedOut") is False
                     and native.get("stdoutBytes") == 0 and native.get("stdoutSha256") == empty
                     and sdk_lines == [f"EXACT_STDOUT 0 {empty}", "EXACT_RESULT 0"])
        observation = {"requestSha256": hashlib.sha256(document.encode()).hexdigest(), "sdk": sdk_lines,
                       "nativeStatus": native["status"], "nativeExit": native.get("exitCode"),
                       "nativeMessage": diagnostic, "sdkMarkerCreated": sdk_touched, "nativeMarkerCreated": native_touched}
        if not valid or sdk_touched != (field is None) or native_touched != (field is None):
            raise AssertionError(f"{profile} ingress {case} disagrees with the registered disposition: {observation}")
        results[case] = observation
    return {"status": "passed", "declarations": results}


def dns(reference, command, env, work, sandbox, address, run):
    label = secrets.token_hex(10).encode()
    name = bytes([len(label)]) + label + b"\x04test\x00"
    question = name + struct.pack("!HH", 1, 1)
    transaction = secrets.token_bytes(2)
    query = transaction + struct.pack("!HHHHH", 0x0100, 1, 0, 0, 0) + question
    answer = transaction + struct.pack("!HHHHH", 0x8180, 1, 1, 0, 0) + question
    answer += b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, 0, 4) + bytes([192, 0, 2, 7])
    visits = []

    class Resolver(socketserver.BaseRequestHandler):
        def handle(self):
            data, sock = self.request
            if data == query:
                visits.append(True)
                sock.sendto(answer, self.client_address)

    port_reason = None
    try:
        server = socketserver.UDPServer((address, 53), Resolver)
    except OSError as failure:
        if failure.errno not in (errno.EACCES, errno.EADDRINUSE):
            raise
        port_reason = str(failure)
        server = socketserver.UDPServer((address, 0), Resolver)
    with server, serving(server):
        port = server.server_address[1]
        request = network_request(work)
        request["process"]["commandLine"] = command_for(sandbox, "dns", """import socket, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
    sock.settimeout(2)
    try:
        sock.connect((sys.argv[1], int(sys.argv[2])))
        sock.send(bytes.fromhex(sys.argv[3]))
        actual = sock.recv(512)
    except (ConnectionRefusedError, TimeoutError, PermissionError):
        sys.exit(9)
if actual != bytes.fromhex(sys.argv[4]): sys.exit(42)
print('korda-mxc-public-security-control')
""", address, port, query.hex(), answer.hex())
        rule = {"to": [{"cidr": address + "/32"}], "ports": [{"protocol": "udp", "port": port}]}
        request["network"] = {"egress": {"default": "deny", "allow": [rule]}, "ingress": {"default": "deny", "hostLoopback": "deny"}}
        for case, code in (("allow", 0), ("deny", 9), ("allow-again", 0)):
            policy = copy.deepcopy(request)
            if case == "deny": policy["network"]["egress"]["deny"] = [rule]
            compare(reference, command, env, work, run, "dns-" + case, policy, code, visits)
    result = {"status": "passed", "transport": "udp", "testedPort": port, "responses": len(visits), "allowDenyAllow": [0, 9, 0]}
    if port_reason:
        result["standardPortPending"] = {"reason": port_reason, "retest": "Disposable local UDP/53 is available to the test identity"}
    return result


@contextlib.contextmanager
def marker_proxy(uri, visits, port=0):
    """Serve exactly one expected URI from loopback without forwarding or resolution."""
    class MarkerProxy(socketserver.StreamRequestHandler):
        def handle(self):
            self.request.settimeout(2)
            try:
                if self.rfile.readline(1024).strip() != ("GET " + uri + " HTTP/1.1").encode(): return
                for _ in range(16):
                    if self.rfile.readline(1024) in (b"\r\n", b"\n", b""): break
                visits.append(True)
                self.wfile.write(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + str(len(MARKER)).encode() + b"\r\n\r\n" + MARKER)
            except (ConnectionError, TimeoutError):
                pass

    class LocalProxy(socketserver.TCPServer):
        allow_reuse_address = True

    with LocalProxy(("127.0.0.1", port), MarkerProxy) as server, serving(server):
        yield server.server_address[1]


def mixed_proxy_refusal(reference, command, env, work, run, request, visits):
    mixed = copy.deepcopy(request)
    mixed["network"]["egress"]["default"] = "allow"
    invalid = work / "proxy-mixed.json"
    invalid.write_text(json.dumps(mixed))
    before = len(visits)
    sdk = run([*command, "exact", invalid], env)
    native = reference.run(invalid.read_text(), retain=False)
    diagnostic = native.get("nativeDetail", {}).get("message", "")
    expected = ("Configuration parse error: runtimeConfig.networkProxy requires "
                "network.egress.default='deny' with no direct allow or deny rules")
    if not (native["status"] == 1 and native.get("exitCode") is None and diagnostic == expected
            and len(visits) == before and sdk.splitlines() == [f"EXACT_SETUP 1 {expected}"]):
        raise AssertionError(f"Mixed-direction/proxy configuration did not receive the registered refusal: {sdk}; {diagnostic}")
    return expected


def mixed_proxy_control(reference, command, env, work, run):
    request = network_request(work)
    request["process"]["commandLine"] = "/usr/bin/true"
    request["network"] = {"egress": {"default": "deny"}, "ingress": {"default": "deny", "hostLoopback": "deny"}}
    visits = []
    with marker_proxy("http://korda-mxc-owned.invalid/" + secrets.token_hex(16), visits) as port:
        request["runtimeConfig"] = {"networkProxy": f"http://127.0.0.1:{port}"}
        diagnostic = mixed_proxy_refusal(reference, command, env, work, run, request, visits)
    return {"status": "passed", "nativeStatus": 1, "diagnostic": diagnostic, "ownedProxyReplies": len(visits)}


def proxy(reference, command, env, work, sandbox, run, *, origin_control=None):
    nonce = secrets.token_hex(16)
    uri = "http://korda-mxc-owned.invalid/" + nonce
    visits = []

    request = network_request(work)
    request["process"]["commandLine"] = command_for(sandbox, "proxy", """import http.client, os, sys, urllib.parse
endpoint=urllib.parse.urlsplit(os.environ['HTTP_PROXY'])
connection=http.client.HTTPConnection(endpoint.hostname, endpoint.port, timeout=2)
try:
    connection.request('GET',sys.argv[1])
    response=connection.getresponse()
    if response.status!=200: sys.exit(42)
    sys.stdout.buffer.write(response.read(128))
except (ConnectionError, TimeoutError, OSError):
    sys.exit(9)
finally:
    connection.close()
""", uri)
    request["network"] = {"egress": {"default": "deny"}, "ingress": {"default": "deny", "hostLoopback": "deny"}}
    with marker_proxy(uri, visits) as port:
        request["runtimeConfig"] = {"networkProxy": "http://127.0.0.1:" + str(port)}
        compare(reference, command, env, work, run, "proxy-available", request, 0, visits)
        expected = mixed_proxy_refusal(reference, command, env, work, run, request, visits)
    compare(reference, command, env, work, run, "proxy-closed", request, 9, visits)
    with marker_proxy(uri, visits, port):
        compare(reference, command, env, work, run, "proxy-restored", request, 0, visits)
        endpoint_responses = len(visits)
        direct = None
        if origin_control is not None:
            direct = origin_control(request)
            if len(visits) != endpoint_responses:
                raise AssertionError("The ordinary TCP client unexpectedly contacted the marker proxy")
            confirmed = compare(reference, command, env, work, run, "proxy-confirmed", request, 0, visits)
    result = {"status": "passed", "externalEndpointAvailableClosedRestored": [0, 9, 0],
              "responses": endpoint_responses, "mixedConfigurationRejected": expected}
    if direct is not None:
        result["ordinaryOrigin"] = direct
        result["proxyStillWorking"] = confirmed
    return result
