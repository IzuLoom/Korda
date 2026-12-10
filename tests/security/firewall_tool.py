"""Pair a real Linux firewall prerequisite failure with an identical working request."""
import errno
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys

from network_services import network_request

TOOL = "iptables-restore"
# Pinned Bubblewrap host_tools searches all six directories even with an empty PATH.
SEARCH = ("/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin")
EMPTY = hashlib.sha256(b"").hexdigest()


def visible_tool_paths(name, directories):
    paths = {}
    for directory in directories:
        path = Path(directory) / name
        try:
            mode = path.stat().st_mode
        except FileNotFoundError as error:
            if error.errno != errno.ENOENT:
                raise
            paths[str(path)] = {"errno": error.errno}
            continue
        if not stat.S_ISREG(mode) or not os.access(path, os.X_OK):
            raise AssertionError(f"The tool at {path} is not an executable file")
        with path.open("rb") as stream:
            paths[str(path)] = {"sha256": hashlib.file_digest(stream, "sha256").hexdigest()}
    return paths


def native_observation(library, request):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "integration/parity"))
    from upstream import Reference
    result = Reference(library).run(request.read_text(), retain=False)
    if result["status"]:
        print("EXACT_SETUP", result["status"], result["nativeDetail"]["message"])
    else:
        if result["timedOut"] or result["stderrBytes"]:
            raise AssertionError("The marker workload timed out or wrote unexpected stderr")
        print("EXACT_STDOUT", result["stdoutBytes"], result["stdoutSha256"])
        print("EXACT_RESULT", result["exitCode"])


def observe(command, env, marker, run, present, tool=TOOL):
    marker.unlink(missing_ok=True)
    lines = run(command, env).strip().splitlines()
    created = marker.is_file()
    reason = f"EXACT_SETUP 12 Bubblewrap: network.egress requires '{TOOL}', which was not found on PATH or in "
    positive = lines == ["EXACT_STDOUT 0 " + EMPTY, "EXACT_RESULT 0"] and created
    refused = False
    if len(lines) == 1:
        if tool == TOOL:
            refused = lines[0].startswith(reason + ", ".join(SEARCH) + ".")
        else:
            refused = re.fullmatch(r"EXACT_SETUP 12 Network policy error: iptables -N [\w-]+ failed: "
                                   r"nsenter: failed to execute iptables: No such file or directory", lines[0]) is not None
    negative = refused and not created
    if not (positive if present else negative):
        raise AssertionError(f"Firewall tool present={present}: marker={created}, observation={lines!r}")
    return {"markerCreated": created, "output": lines}


def bubblewrap_view(fixture, work, env):
    cache = env["XDG_CACHE_HOME"]
    env = dict(env, PATH=os.pathsep.join(SEARCH), XDG_CACHE_HOME="/mnt")
    bwrap = shutil.which("bwrap", path=env["PATH"])
    if not bwrap or not Path("/dev/net/tun").exists():
        return {"status": "blocked", "reason": "The paired private fixture needs bwrap and the existing /dev/net/tun"}
    wrapper = [bwrap, "--die-with-parent", "--ro-bind", "/", "/", "--dev", "/dev",
               "--dev-bind", "/dev/net/tun", "/dev/net/tun", "--proc", "/proc", "--bind", str(work), str(work),
               "--bind", cache, "/mnt"]
    directories = sorted({Path(path).resolve() for path in SEARCH if (Path(path) / TOOL).is_file()})
    if not directories:
        return {"status": "blocked", "reason": f"No installed {TOOL} for the matching positive control"}
    # Both views expose the same original files through read-only mounts. Only
    # test-owned links are changed; no system directory entry is ever removed.
    links = []
    for index, directory in enumerate(directories):
        original = fixture / f"original-{index}"
        shadow = fixture / f"view-{index}"
        original.mkdir()
        shadow.mkdir()
        for entry in directory.iterdir():
            (shadow / entry.name).symlink_to(original / entry.name)
        links.append((shadow / TOOL, original / TOOL))
        wrapper.extend(["--ro-bind", str(directory), str(original), "--ro-bind", str(shadow), str(directory)])
    wrapper.append("--")
    probe = subprocess.run([*wrapper, "/usr/bin/true"], env=env, capture_output=True, text=True, timeout=15)
    if probe.returncode:
        diagnostic = probe.stderr.strip()
        if diagnostic.startswith("bwrap: Creating new namespace failed: Operation not permitted"):
            return {"status": "blocked", "category": "permission", "reason": diagnostic}
        raise AssertionError("Cannot establish private firewall test view: " + diagnostic)
    return wrapper, env, links, {}


def lxc_view(fixture, env):
    namespaces = {kind: os.readlink(f"/proc/self/ns/{kind}") for kind in ("net", "mnt")}
    if os.geteuid() != 0 or any(identifier == os.readlink(f"/proc/1/ns/{kind}") for kind, identifier in namespaces.items()):
        return {"status": "blocked", "reason": "The LXC firewall control needs root in a private network and mount namespace"}
    default = Path("/var/lib/lxc")
    store = Path(env.get("LXC_PATH", ""))
    if (not store.is_absolute() or not store.is_dir() or not default.samefile(store)
            or store.samefile("/proc/1/root/var/lib/lxc") or any(store.iterdir())):
        return {"status": "blocked", "reason": "The LXC firewall control needs an empty private LXC_PATH mounted on /var/lib/lxc"}
    links = json.loads(subprocess.check_output(["ip", "-j", "-d", "link", "show"], env=env, text=True, timeout=10))
    interfaces = {link["ifname"]: link.get("linkinfo", {}).get("info_kind") for link in links}
    if set(interfaces) != {"lo", "lxcbr0"} or interfaces["lxcbr0"] != "bridge":
        return {"status": "blocked", "reason": "The LXC firewall control needs only loopback and the private LXC bridge"}
    if any(json.loads(subprocess.check_output(["ip", "-j", family, "route", "show", "default"], env=env,
                                              text=True, timeout=10)) for family in ("-4", "-6")):
        return {"status": "blocked", "reason": "The LXC firewall control needs an isolated bridge without a default route"}
    # LXC invokes nsenter -n iptables through PATH. Reproduce that lookup with
    # real executables, changing only one link in a directory private to this process.
    commands = fixture / "bin"
    commands.mkdir(mode=0o700)
    for directory in map(Path, SEARCH):
        if not directory.is_dir():
            continue
        for entry in directory.iterdir():
            link = commands / entry.name
            if not link.is_symlink() and entry.is_file() and os.access(entry, os.X_OK):
                link.symlink_to(entry)
    selected = commands / "iptables"
    if not selected.is_symlink():
        return {"status": "blocked", "reason": "No installed iptables for the matching LXC positive control"}
    proof = {"namespaces": namespaces, "interfaces": interfaces, "store": str(store),
             "storeDevice": store.stat().st_dev, "storeInode": store.stat().st_ino}
    return [], dict(env, PATH=str(commands), LC_ALL="C"), [(selected, selected.readlink())], proof


def check(reference, command, env, work, sandbox, run, profile="bubblewrap"):
    fixture = work / "firewall-tool"
    fixture.mkdir(mode=0o700)
    marker = sandbox / "firewall-tool-marker"
    request = network_request(work)
    request["process"]["commandLine"] = shlex.join(["/usr/bin/touch", str(marker)])
    # Select the rule-enforced path. The marker workload makes no network connection.
    request["network"] = {"egress": {"default": "deny", "allow": [
        {"to": [{"cidr": "192.0.2.1/32"}], "ports": [{"protocol": "tcp", "port": 1024}]}]},
        "ingress": {"default": "deny", "hostLoopback": "deny"}}
    document = fixture / "request.json"
    document.write_text(json.dumps(request))
    view = bubblewrap_view(fixture, work, env) if profile == "bubblewrap" else lxc_view(fixture, env)
    if isinstance(view, dict):
        return view
    wrapper, env, links, isolation = view
    tool = links[0][0].name
    search = env["PATH"].split(os.pathsep)
    results = {}
    failures = []
    for phase in ("present", "absent", "restored"):
        for link, target in links:
            if phase == "absent":
                link.unlink()
            elif phase == "restored":
                link.symlink_to(target)
        sdk = [*wrapper, *command, "exact", document]
        native = [*wrapper, sys.executable, __file__, reference.native._name, document]
        results[phase] = {}
        try:
            paths = json.loads(run([*wrapper, sys.executable, __file__, "--lookup", tool], env))
            results[phase]["lookup"] = paths
            if (any("sha256" in value for value in paths.values()) != (phase != "absent")
                    or (phase == "restored" and paths != results["present"].get("lookup"))):
                raise AssertionError(f"The measured {tool} search results did not match {phase}")
        except (AssertionError, OSError, RuntimeError, ValueError, subprocess.SubprocessError) as failure:
            failures.append(phase + "/lookup")
            results[phase]["lookupError"] = str(failure)
        for name, invocation in (("sdk", sdk), ("native", native)):
            try:
                results[phase][name] = observe(invocation, env, marker, run, phase != "absent", tool)
            except (AssertionError, OSError, RuntimeError, subprocess.SubprocessError) as failure:
                failures.append(f"{phase}/{name}")
                results[phase][name] = {"error": str(failure)}
    if profile == "lxc-privileged" and any(Path(env["LXC_PATH"]).iterdir()):
        raise AssertionError("The private LXC store retained container state after firewall controls")
    return {"status": "failed" if failures else "passed", "failures": failures,
            "tool": tool, "searchDirectories": search, "privateLxcFixture": isolation,
            "requestSha256": hashlib.sha256(document.read_bytes()).hexdigest(), "observations": results}


if __name__ == "__main__":
    if sys.argv[1] == "--lookup":
        print(json.dumps(visible_tool_paths(sys.argv[2], os.environ["PATH"].split(os.pathsep))))
    else:
        native_observation(Path(sys.argv[1]), Path(sys.argv[2]))
