"""Check case scheduling and receipt status with controlled local fixtures."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import Mock, patch

import check
import controls
import firewall_tool


def completed_filesystem_controls():
    return {
        "unixEndpoint": {"status": "passed"}, "publishedFile": {"status": "passed"},
        "filesystemVolume": {"status": "passed"}, "readonlyPublication": {"status": "passed"},
        "mountedVersions": {"status": "passed", "mountedBoundary": {"status": "passed"},
                            "aliasUpdates": {"status": "passed"}},
    }


class ResultTests(unittest.TestCase):
    def test_failed_retry_replaces_only_the_requested_security_receipt(self):
        args = argparse.Namespace(validation_profile="local-linux-integration", mode="jvm", backend="bubblewrap")
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            receipt = output / "evidence-local-linux-integration-jvm-bubblewrap.json"
            adjacent = output / "evidence-full-all-all.json"
            previous = '{"completeNode": true}'
            adjacent.write_text(previous)
            missing = output / "removed.jar"
            for reason, failure, status in ((str(missing), None, 1), ("javac", FileNotFoundError(
                    "Required Java 25 tool is unavailable: javac"), 2)):
                with self.subTest(status=status):
                    receipt.write_text(previous)
                    with contextlib.ExitStack() as stack:
                        stack.enter_context(patch.dict(os.environ, {"MXC_CANDIDATE_JAR": str(missing)}))
                        if failure is not None:
                            stack.enter_context(patch.object(check.support, "candidate", side_effect=failure))
                        self.assertEqual(check.run_check(args, output), status)
                    report = json.loads(receipt.read_text())
                    self.assertFalse(report["completeNode"])
                    self.assertEqual(report["status"], "failed" if status == 1 else "blocked")
                    self.assertIn(reason, report["reason"])
                    self.assertEqual(adjacent.read_text(), previous)
            with (output / "security.lock").open("a") as owner:
                check.fcntl.flock(owner, check.fcntl.LOCK_EX)
                actual = receipt.read_bytes()
                with self.assertRaises(BlockingIOError):
                    check.run_check(args, output)
                self.assertEqual(receipt.read_bytes(), actual)

    def test_cleanup_failure_replaces_provisional_success(self):
        args = argparse.Namespace(validation_profile="full", mode=None, backend=None)
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            name = "evidence-full-all-all.json"
            def provisional(_args, _private, _output, staging, _validation):
                (staging / name).write_text('{"completeNode":true}')
                raise RuntimeError("controlled incomplete cleanup")
            with patch.object(check, "check", side_effect=provisional):
                self.assertEqual(check.run_check(args, output), 1)
            data = json.loads((output / name).read_text())
            self.assertFalse(data["completeNode"])
            self.assertIn("controlled incomplete cleanup", data["reason"])

    def test_proxy_only_connection_must_never_reach_the_owned_origin(self):
        empty = hashlib.sha256(b"").hexdigest()
        expected = f"EXACT_STDOUT 0 {empty}\nEXACT_RESULT 9"
        for source in ("none", "sdk", "native"):
            with self.subTest(source=source), tempfile.TemporaryDirectory() as temp:
                accepts = []
                def sdk(*unused):
                    if source == "sdk":
                        accepts.append(True)
                    return expected
                def original(*args, **kwargs):
                    if source == "native":
                        accepts.append(True)
                    return {"status": 0, "exitCode": 9, "timedOut": False,
                            "stdoutBytes": 0, "stdoutSha256": empty}
                args = (Mock(run=original), ["owned"], {}, Path(temp), sdk, "origin", {}, 9, [])
                if source == "none":
                    result = controls.network_services.compare(*args, accepts=accepts)
                    self.assertEqual(result["sdkAcceptedConnections"], 0)
                    self.assertEqual(result["nativeAcceptedConnections"], 0)
                else:
                    with self.assertRaisesRegex(AssertionError, "differs from the expected"):
                        controls.network_services.compare(*args, accepts=accepts)

    def test_completed_check_revalidates_the_exact_candidate_bytes(self):
        with tempfile.TemporaryDirectory() as temp:
            jar = Path(temp) / "candidate.jar"
            jar.write_bytes(b"original")
            expected = hashlib.sha256(b"original").hexdigest()
            self.assertEqual(check.verify_candidate(jar, expected)["sha256"], expected)
            jar.write_bytes(b"changed")
            self.assertEqual(check.observe(check.verify_candidate, jar, expected)["status"], "failed")
            jar.unlink()
            self.assertEqual(check.observe(check.verify_candidate, jar, expected)["status"], "failed")

    def test_live_firewall_lookup_distinguishes_absent_from_unusable(self):
        with tempfile.TemporaryDirectory() as tmp:
            tool = Path(tmp) / "owned-tool"
            self.assertEqual(firewall_tool.visible_tool_paths(tool.name, [tmp]), {str(tool): {"errno": 2}})
            tool.write_bytes(b"marker")
            tool.chmod(0o600)
            with self.assertRaisesRegex(AssertionError, "not an executable file"):
                firewall_tool.visible_tool_paths(tool.name, [tmp])
            tool.chmod(0o700)
            self.assertEqual(firewall_tool.visible_tool_paths(tool.name, [tmp]),
                             {str(tool): {"sha256": hashlib.sha256(b"marker").hexdigest()}})

    def test_missing_firewall_requires_exact_tool_refusal_and_marker_controls(self):
        reason = ("EXACT_SETUP 12 Bubblewrap: network.egress requires 'iptables-restore', which was "
                  "not found on PATH or in " + ", ".join(firewall_tool.SEARCH) + ".")
        success = "EXACT_STDOUT 0 " + firewall_tool.EMPTY + "\nEXACT_RESULT 0"
        with tempfile.TemporaryDirectory() as tmp:
            marker = Path(tmp) / "owned-marker"
            for present, message, created, acceptable in (
                    (True, success, True, True), (False, reason, False, True),
                    (True, success, False, False), (False, reason, True, False),
                    (False, reason.replace("iptables-restore", "ip6tables"), False, False),
                    (False, success, False, False)):
                def run(_command, _env):
                    if created:
                        marker.touch()
                    return message
                with self.subTest(present=present, message=message, marker=created):
                    if acceptable:
                        self.assertEqual(firewall_tool.observe([], {}, marker, run, present)["markerCreated"], created)
                    else:
                        with self.assertRaises(AssertionError):
                            firewall_tool.observe([], {}, marker, run, present)

    def test_lxc_requires_failure_to_execute_the_exact_firewall_tool(self):
        reason = ("EXACT_SETUP 12 Network policy error: iptables -N MXC-controlled-test failed: "
                  "nsenter: failed to execute iptables: No such file or directory")
        with tempfile.TemporaryDirectory() as tmp:
            marker = Path(tmp) / "marker"
            self.assertFalse(firewall_tool.observe([], {}, marker, lambda *_: reason, False, "iptables")["markerCreated"])
            for malformed in (reason.replace("execute iptables", "execute ip6tables"),
                              reason.replace("No such file or directory", "Permission denied")):
                with self.assertRaises(AssertionError):
                    firewall_tool.observe([], {}, marker, lambda *_: malformed, False, "iptables")

    def test_hosted_permission_blocker_excludes_missing_tools_and_version_mismatch(self):
        mixed = self.enterContext(patch.object(controls.network_services, "mixed_proxy_control", return_value={"status": "passed"}))
        with patch.object(controls.os, "geteuid", return_value=1000):
            permission = controls.network_controls(None, None, {}, None, None, "lxc-unprivileged", None)
        self.assertEqual(permission["effectiveUid"], 1000)
        with patch.object(controls.shutil, "which", return_value=None):
            tools = controls.network_controls(None, None, {"PATH": ""}, None, None, "bubblewrap", None)
        self.assertEqual(mixed.call_count, 2)
        self.assertEqual(permission["mixedProxyConfiguration"]["status"], "passed")
        self.assertEqual(tools["mixedProxyConfiguration"]["status"], "passed")
        self.assertIn("slirp4netns", tools["tools"])
        mixed.side_effect = AssertionError("unexpected proxy configuration accepted")
        with patch.object(controls.os, "geteuid", return_value=1000):
            failed = controls.network_controls(None, None, {}, None, None, "lxc-unprivileged", None)
        self.assertEqual(failed["status"], "failed")
        self.assertEqual(failed["mixedProxyConfiguration"]["status"], "failed")
        hosted = "hosted-linux-integration"
        self.assertTrue(check.optional_blocker(hosted, "network", permission))
        self.assertFalse(check.optional_blocker(hosted, "network", tools))
        self.assertFalse(check.optional_blocker(hosted, "missingReadonlyTarget",
                                               {"version": "bubblewrap 0.10.0", "status": "blocked"}))
        self.assertFalse(check.optional_blocker(hosted, "filesystem", permission))

    def test_missing_candidate_or_output_fails_and_missing_java_tool_blocks(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            tool = check.support.java_support()
            with patch.dict(os.environ, {"MXC_CANDIDATE_JAR": str(directory / "missing.jar"), "JAVA_HOME": temp}):
                candidate = check.observe(tool.sdk)
                self.assertEqual(candidate["status"], "failed")
                self.assertIn("missing.jar", candidate["reason"])
                self.assertEqual(check.observe(tool.java_tool, "native-image")["status"], "blocked")
            self.assertEqual(check.observe((directory / "missing-policy.json").read_text)["status"], "failed")

    def test_descriptor_control_opens_an_actual_inherited_marker(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            (work / "marker.txt").write_text(check.MARKER)
            (work / "descriptor.json").write_text("{}")
            received = []
            def probe(command, _env, *, pass_fds):
                descriptor, = pass_fds
                self.assertEqual(command[-1], descriptor)
                payload = subprocess.check_output([sys.executable, "-c",
                    "import os, sys; print(os.pread(int(sys.argv[1]), 4096, 0).decode(), end='')",
                    str(descriptor)], pass_fds=pass_fds)
                self.assertEqual(payload.decode(), check.MARKER)
                received.append(descriptor)
                return "DESCRIPTOR_VERIFIED\nCALLER_DESCRIPTOR false 0\nCALLER_DESCRIPTOR true 1"
            def reference(_request, *, retain):
                return {"status": 0, "timedOut": False, "exitCode": int(not os.get_inheritable(received[0])), "stderrBytes": 0}
            with patch.object(check, "run", probe):
                result = check.descriptor_case(Mock(run=reference), ["sdk"], {}, [work, None, None, work, None])
            self.assertEqual(result["callerDescriptor"], {"inheritable": "visible", "closeOnExec": "absent"})
            with self.assertRaises(OSError):
                os.fstat(received[0])

    def test_selected_backend_blocker_cannot_be_hidden_by_another_positive_lane(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            args = argparse.Namespace(mode="jvm", backend=None)
            profiles = ["bubblewrap", "lxc-unprivileged"]
            results = {"bubblewrap/jvm": {"status": "passed", "positiveBackendAcceptance": True,
                                             **completed_filesystem_controls(),
                                             "network": {"status": "passed", "providerLifetime": {"status": "passed"}, "proxy": {"status": "passed", "ordinaryOrigin": {"status": "passed"}}},
                                          "ui": {"verified": []}},
                       "lxc-unprivileged/jvm": {"status": "blocked", "reason": "lxc-start missing after dispatch"}}
            for validation in ("local-linux-integration", "hosted-linux-integration"):
                with self.subTest(validation=validation), patch.dict(os.environ, {"MXC_CI_BACKEND_PROFILES": json.dumps(profiles)}):
                    self.assertEqual(check.write_report(output, args, validation, ["jvm"], profiles,
                                     {"jarSha256": "unit-test"}, results, [], ["lxc-unprivileged/jvm"], []), 2)

    def test_truncated_loader_fixture_records_failure_and_runs_next_case(self):
        cases = {key: check.LOADER_FIXTURES[key] for key in ("control", "missing-symbol", "wrong-native-version")}
        with tempfile.TemporaryDirectory() as temp, contextlib.ExitStack() as stack:
            private = Path(temp)
            workspace = private / "loader-owned/workspace"
            for case in cases:
                (workspace / case).mkdir(parents=True)
            (workspace / "missing-symbol/fixture-only.jar").write_bytes(b"PK\x03\x04")
            for case in ("control", "wrong-native-version"):
                with zipfile.ZipFile(workspace / case / "fixture-only.jar", "w") as archive:
                    archive.writestr("META-INF/korda-mxc/linux-x86_64/native/libmxc_ffi.so", b"fixture")
            image = private / "fixture-image"
            image.write_text("function-level execution control")
            stack.enter_context(patch.object(check, "LOADER_FIXTURES", cases))
            stack.enter_context(patch.object(check.linux, "native_image", return_value=image))
            def response(command, env):
                if command[1] == "load":
                    library = Path(env["XDG_CACHE_HOME"]) / "libmxc_ffi.so"
                    library.write_bytes(b"fixture")
                    return f"LOADED linux-x86_64 1.1.0 {library}\n"
                return "EXPECTED RUNTIME_MISMATCH\n"
            run = stack.enter_context(patch.object(check, "run", side_effect=response))
            results = dict(check.loader_fixture_results(Mock(), private, [], private, "linux-x86_64"))
            self.assertEqual(results["missing-symbol"]["status"], "failed")
            self.assertIn("BadZipFile", results["missing-symbol"]["reason"])
            self.assertEqual(results["wrong-native-version"]["status"], "passed")
            self.assertEqual(run.call_args.args[0], [image, "sticky", "RUNTIME_MISMATCH", cases["wrong-native-version"][1]])

    def test_unpaired_refusal_is_observed_but_cannot_attest_enforcement(self):
        denied = {"status": "passed", "observation": "EXPECTED RUNTIME_MISMATCH"}
        failed = {"status": "failed", "reason": "the ordinary matching control could not run"}
        observed = []
        def fixture(case, *_):
            observed.append(case)
            return failed if case == "control" else denied.copy()
        with patch.object(check, "loader_fixture_image", side_effect=fixture):
            results = dict(check.loader_fixture_results(None, None, [], None, "linux-x86_64"))
        self.assertEqual(observed, list(check.LOADER_FIXTURES))
        self.assertEqual(results["control"], failed)
        for case in observed[1:]:
            self.assertEqual((results[case]["status"], results[case]["observation"]), ("unverified", denied["observation"]))
            self.assertEqual(results[case]["requiredControl"], "loader-fixture/native-image/control")
        self.assertEqual(check.paired(failed, denied, "pristine/jvm"), failed)

    def test_local_and_hosted_backend_observations(self):
        registered = list(check.linux.PROFILES)
        for validation in ("local-linux-integration", "hosted-linux-integration"):
            cases = [
                (registered[:2], {registered[2]: "root identity unavailable"}, True),
                ([], {name: "host prerequisite unavailable" for name in registered}, True),
                ([], {registered[0]: "permission denied"}, False),
                (registered, {registered[0]: "permission denied"}, False),
                ([*registered, registered[0]], {}, False),
                (registered[1:], {registered[0]: ["permission denied"]}, False),
                (registered[1:], {registered[0]: "   "}, False),
            ]
            for selected, deferred, valid in cases:
                with self.subTest(validation=validation, selected=selected), patch.dict(os.environ, {
                    "MXC_CI_BACKEND_PROFILES": json.dumps(selected),
                    "MXC_CI_DEFERRED_PROFILES": json.dumps(deferred)}, clear=True):
                    if valid:
                        self.assertEqual(check.backend_scope(validation, None), (selected, deferred))
                    else:
                        with self.assertRaises(ValueError):
                            check.backend_scope(validation, None)

    def test_security_image_rebuilds_changed_executable_and_compiled_classes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            compiler = root / "compiler"
            compiler.write_text(
                "#!/bin/sh\n"
                'if [ "$1" = --version ]; then echo fixture-compiler; exit 0; fi\n'
                'for output in "$@"; do :; done\n'
                'echo fixture-image > "$output" && chmod +x "$output"\n')
            compiler.chmod(0o700)
            jar = root / "sdk.jar"
            jar.write_bytes(b"fixture SDK")
            source = root / "Example.java"
            source.write_text("// source fixture")
            classes = root / "classes"
            classes.mkdir()
            compiled = classes / "Example.class"
            compiled.write_bytes(b"original fixture classes")

            def build():
                tools = Mock()
                tools.java_tool.return_value = compiler
                return check.launcher("native-image", tools, jar, [], classes, root, [source])[0]

            original = build()
            original.write_bytes(b"changed cached image")
            self.assertEqual(build().read_text(), "fixture-image\n")
            compiled.write_bytes(b"changed fixture classes")
            self.assertNotEqual(build(), original)

    def test_early_failures_preserve_independent_work_and_receipt(self):
        calls = []

        def timeout(*_):
            subprocess.run([sys.executable, "-c", "import time; time.sleep(5)"], timeout=.1, check=True)

        def line(command, _env, expected):
            calls.append(command[1])
            return {"status": "passed", "line": expected}

        def late(name):
            def run(*_):
                calls.append(name)
                return {"status": "passed", "verified": []}
            return run

        with tempfile.TemporaryDirectory() as temporary, contextlib.ExitStack() as stack:
            work = Path(temporary)
            stack.enter_context(patch.object(check, "expect_line", line))
            stack.enter_context(patch.object(check, "policy_case", timeout))
            stack.enter_context(patch.object(check, "descriptor_case", side_effect=PermissionError("controlled fd")))
            stack.enter_context(patch.object(check, "sentinel_case", side_effect=check.UnavailableFixture("controlled fixture unavailable")))
            families = ["sibling_visibility", "missing_readonly_target", "filesystem_controls", "network_controls", "ui_controls"]
            for family in families:
                stack.enter_context(patch.object(check, family, late(family)))
            lane = check.backend_case(None, ["local-control"], "jvm", "bubblewrap", work / "case")
            self.assertEqual(calls, ["prepare", "environment", *families])
            self.assertIn("TimeoutExpired", lane["filesystem"]["reason"])
            self.assertEqual(lane["descriptor"]["status"], "failed")
            self.assertEqual(lane["noFallback"]["status"], "blocked")
            self.assertEqual(lane["ui"]["status"], "passed")

    def test_ingress_requires_field_specific_refusal_and_separate_absent_markers(self):
        digest = hashlib.sha256(b"").hexdigest()
        for failure in ("wrong-field", "sdk-marker", "native-marker"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as tmp:
                work = Path(tmp)
                marker = work / "ingress-control-marker"
                (work / "allow.json").write_text(json.dumps({"process": {}, "filesystem": {"readonlyPaths": []}}))
                name = "hostLoopback" if failure == "wrong-field" else "default"
                reason = f"Bubblewrap: network.ingress.{name}='allow' is not supported."

                def sdk(args, _env):
                    assert not marker.exists()
                    if json.loads(args[-1].read_text())["network"]["ingress"]["default"] == "allow":
                        if failure == "sdk-marker":
                            marker.touch()
                        return "EXACT_SETUP 12 " + reason
                    marker.touch()
                    return f"EXACT_STDOUT 0 {digest}\nEXACT_RESULT 0"

                def native(document, *, retain):
                    assert not marker.exists()
                    if json.loads(document)["network"]["ingress"]["default"] == "allow":
                        if failure == "native-marker":
                            marker.touch()
                        return {"status": 12, "nativeDetail": {"message": reason}}
                    marker.touch()
                    return {"status": 0, "exitCode": 0, "timedOut": False, "stdoutBytes": 0, "stdoutSha256": digest}

                with self.assertRaisesRegex(AssertionError, "ingress default disagrees"):
                    controls.network_services.ingress_controls(Mock(run=native), ["sdk"], {}, work, work, "bubblewrap", sdk)

    def test_ui_failure_keeps_both_engines_and_later_rows(self):
        observed = []

        def run(command, _env):
            name = command[-1].name
            if name == "first.json":
                raise PermissionError("controlled SDK failure")
            return "SCHEMA_VERIFIED " + name

        class Reference:
            def run(self, request, *, retain):
                name = json.loads(request)["name"]
                observed.append(name)
                if name == "second":
                    raise TimeoutError("controlled native timeout")
                return {"status": 0, "exitCode": 0, "timedOut": False,
                        "stdoutSha256": hashlib.sha256(controls.MARKER).hexdigest()}

        requests = {name + ".json": {"name": name} for name in ("first", "second", "third")}
        with tempfile.TemporaryDirectory() as temporary:
            result = controls.verify_ui_rows(["local-control"], {}, Path(temporary), requests, run, Reference())
        self.assertEqual(observed, ["first", "second", "third"])
        self.assertEqual(result["verified"], ["third.json"])
        self.assertEqual(result["status"], "failed")
        self.assertEqual(set(result["failures"]["first.json"]), {"sdk"})
        self.assertEqual(set(result["failures"]["second.json"]), {"upstream"})

    def test_full_disposition_requires_every_profile_and_mode(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            (output / "coverage.json").write_text(json.dumps({
                "sourceRows": [{"sourceId": "ui-fixture", "cases": ["one-ui-case"]}], "releasePending": [], "laneControls": {}}))
            modes = ["jvm", "native-image"]
            args = argparse.Namespace(mode=None, backend=None)
            results = {f"{profile}/{mode}": {"status": "passed", "positiveBackendAcceptance": True,
                                             **completed_filesystem_controls(),
                                             "network": {"status": "passed", "providerLifetime": {"status": "passed"}, "proxy": {"status": "passed", "ordinaryOrigin": {"status": "passed"}}},
                                             "ui": {"verified": ["one-ui-case"]}}
                       for profile in check.linux.PROFILES for mode in modes}
            with patch.object(check, "HERE", output):
                self.assertEqual(check.write_report(output, args, "full", modes, list(check.linux.PROFILES),
                                                    {"jarSha256": "fixture"}, results, [], [], []), 0)
                results["lxc-privileged/jvm"]["positiveBackendAcceptance"] = False
                self.assertEqual(check.write_report(output, args, "full", modes, list(check.linux.PROFILES),
                                                    {"jarSha256": "fixture"}, results, [], [], []), 2)
                results["lxc-privileged/jvm"]["positiveBackendAcceptance"] = True
                results["lxc-privileged/native-image"]["ui"]["verified"].clear()
                self.assertEqual(check.write_report(output, args, "full", modes, list(check.linux.PROFILES),
                                                    {"jarSha256": "fixture"}, results, [], [], []), 2)
                del results["lxc-privileged/native-image"]
                self.assertEqual(check.write_report(output, args, "full", modes, list(check.linux.PROFILES),
                                                    {"jarSha256": "fixture"}, results, [], [], []), 2)

    def test_paired_results_are_published_only_for_actual_observations(self):
        args = argparse.Namespace(mode="jvm", backend="bubblewrap")
        profile = "local-linux-integration"
        lane = "bubblewrap/jvm"
        observed = {
            "status": "passed", "positiveBackendAcceptance": True, "ui": {"verified": []},
            **completed_filesystem_controls(),
            "network": {"status": "blocked", "reason": "measured prerequisite"},
        }
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            evidence = {"jarSha256": "controlled"}
            self.assertEqual(check.write_report(output, args, profile, ["jvm"], ["bubblewrap"], evidence,
                                                {lane: observed}, [], [], []), 0)
            matrix = evidence["pairedControls"]
            self.assertEqual(matrix["C07.5-unix-filesystem-visibility"][lane]["status"], "passed")
            self.assertEqual(matrix["C07.4-ordinary-origin"][lane],
                             {"status": "blocked", "reason": "measured prerequisite"})
            self.assertEqual(matrix["C07.5-unix-filesystem-visibility"]["bubblewrap/native-image"]["status"], "not_run")
            self.assertFalse(evidence["completeNode"])
            for label in ("C07.2-nested-mount-boundary", "C07.2-replaced-version-link", "C07.2-readonly-publication"):
                self.assertEqual(matrix[label][lane], {"status": "passed"})
                self.assertEqual(matrix[label]["lxc-privileged/jvm"]["status"], "not_run")
            del observed["mountedVersions"]["aliasUpdates"]
            self.assertEqual(check.write_report(output, args, profile, ["jvm"], ["bubblewrap"], evidence,
                                                {lane: observed}, [], [], []), 1)
            self.assertEqual(evidence["pairedControls"]["C07.2-replaced-version-link"][lane]["status"], "failed")
            observed["mountedVersions"]["aliasUpdates"] = {"status": "passed"}
            del observed["unixEndpoint"]
            self.assertEqual(check.write_report(output, args, profile, ["jvm"], ["bubblewrap"], evidence,
                                                {lane: observed}, [], [], []), 1)
            self.assertEqual(evidence["pairedControls"]["C07.5-unix-filesystem-visibility"][lane]["status"], "failed")
            observed.update(status="blocked", unixEndpoint={"status": "passed"},
                            network={"status": "passed", "proxy": {"status": "passed"}})
            self.assertEqual(check.write_report(output, args, profile, ["jvm"], ["bubblewrap"], evidence,
                                                {lane: observed}, [], [], ["unrelated fixture"]), 1)
            self.assertEqual(evidence["pairedControls"]["C07.4-ordinary-origin"][lane]["status"], "failed")

    def test_return_code_and_written_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            args = argparse.Namespace(mode="jvm", backend="bubblewrap")
            for failure, pending, expected in ((True, True, 1), (False, True, 2), (False, False, 0)):
                result = {"status": "failed" if failure else "blocked" if pending else "passed", "positiveBackendAcceptance": True,
                          **completed_filesystem_controls(),
                          "network": {"status": "passed", "providerLifetime": {"status": "passed"}, "proxy": {"status": "passed", "ordinaryOrigin": {"status": "passed"}}},
                          "ui": {"status": "passed", "verified": []}}
                failed = ["bubblewrap/jvm/descriptor"] if failure else []
                blocked = ["bubblewrap/jvm/noFallback"] if pending else []
                status = check.write_report(output, args, "local-linux-integration", ["jvm"], ["bubblewrap"],
                                            {"jarSha256": "unit-test"}, {"bubblewrap/jvm": result},
                                            failed, [], blocked)
                receipt = json.loads(next(output.glob("evidence-*.json")).read_text())
                self.assertEqual(status, expected)
                self.assertEqual(receipt["lanes"]["bubblewrap/jvm"], result)
                self.assertEqual(receipt["failures"], failed)
                self.assertTrue(set(blocked).issubset(receipt["pending"]))


if __name__ == "__main__":
    unittest.main()
