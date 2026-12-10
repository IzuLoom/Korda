"""Qualify filesystem visibility with one test-owned Unix-domain echo endpoint."""
import contextlib
import copy
import json
import os
import secrets
import socketserver
import tempfile
from pathlib import Path

import network_services


@contextlib.contextmanager
def endpoint(parent, token):
    class Echo(socketserver.StreamRequestHandler):
        def handle(self):
            self.request.settimeout(3)
            if self.rfile.readline(128) == token:
                visits.append(True)
                self.wfile.write(network_services.MARKER)

    visits = []
    with tempfile.TemporaryDirectory(prefix="mxc-socket-", dir=parent) as private:
        directory = Path(private)
        directory.chmod(0o755)
        # sockaddr_un is shorter than a typical deeply nested checkout path.
        # The directory FD identifies the same inode without changing process cwd.
        fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            with socketserver.UnixStreamServer(f"/proc/self/fd/{fd}/echo", Echo) as server:
                (directory / "echo").chmod(0o666)
                with network_services.serving(server):
                    yield directory, visits
        finally:
            os.close(fd)


def verify(reference, command, env, work, sandbox, run):
    token = secrets.token_hex(16)
    base = json.loads((work / "allow.json").read_text())
    results = {}
    with endpoint(sandbox.parent, (token + "\n").encode("ascii")) as (directory, visits):
        base["process"]["commandLine"] = network_services.command_for(sandbox, "unix-client", """import os, socket, sys
with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
    client.settimeout(3)
    try:
        os.chdir(sys.argv[1])
        client.connect('echo')
    except (FileNotFoundError, PermissionError):
        sys.exit(17)
    client.sendall((sys.argv[2] + '\\n').encode('ascii'))
    sys.stdout.buffer.write(client.makefile('rb').read(128))
""", directory, token)
        for stage, code in (("granted", 0), ("ungranted", 17), ("restored", 0)):
            request = copy.deepcopy(base)
            if stage != "ungranted":
                request["filesystem"]["readonlyPaths"].append(str(directory))
            results[stage] = network_services.compare(reference, command, env, work, run, "unix-" + stage,
                                                      request, code, visits)
    return {"status": "passed", "filesystemVisibility": results}
