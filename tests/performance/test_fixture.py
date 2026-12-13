"""Check exclusive ownership of the optional reproducible benchmark path."""
from contextlib import nullcontext, redirect_stderr, redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import check
import guest

from check import fixed_fixture


class FixedFixtureTest(unittest.TestCase):
    def test_owned_path_remains_clean_on_repeat_and_failure(self):
        with tempfile.TemporaryDirectory() as base:
            path = Path(base) / "fixture"
            for i in range(2):
                with self.assertRaisesRegex(RuntimeError, "fixture error"):
                    with fixed_fixture(path):
                        self.assertEqual(list(path.iterdir()), [])
                        (path / "generated").write_text(str(i))
                        with self.assertRaises(FileExistsError):
                            with fixed_fixture(path):
                                self.fail("Concurrent acquisition of the same fixture")
                        raise RuntimeError("fixture error")
                self.assertFalse(path.exists())

    def test_preexisting_or_replaced_paths_survive(self):
        with tempfile.TemporaryDirectory() as base:
            original = Path(base) / "caller"
            original.mkdir()
            marker = original / "unrelated"
            marker.touch()
            with self.assertRaises(FileExistsError):
                with fixed_fixture(original):
                    self.fail("Acquired an existing directory")
            path = Path(base) / "fixture"
            path.symlink_to(original, target_is_directory=True)
            with self.assertRaises(FileExistsError):
                with fixed_fixture(path):
                    self.fail("Acquired a symbolic link")
            path.unlink()
            with self.assertRaisesRegex(RuntimeError, "replaced"):
                with fixed_fixture(path):
                    path.rename(Path(base) / "prior")
                    path.symlink_to(original, target_is_directory=True)
            self.assertTrue(marker.is_file())
            self.assertTrue(path.is_symlink())


class ImageFixtureTest(unittest.TestCase):
    def test_performance_scope_and_failure_classification(self):
        selection = {"MXC_CI_BACKEND_PROFILES": '["bubblewrap"]', "MXC_CI_DEFERRED_PROFILES": "{}"}
        reasons = {"lxc-privileged": "root identity required", "lxc-unprivileged": "no mapped UID"}
        with (patch.dict(os.environ, selection, clear=True), patch("sys.argv", ["check.py"]),
              patch.object(check.resource, "getrlimit", return_value=(4096, 4096)),
              redirect_stdout(StringIO()) as output, redirect_stderr(StringIO()),
              patch.object(check.subprocess, "run"),
              patch.object(check, "run_profile") as measure):
            with patch("shutil.which", return_value="/available"), self.assertRaisesRegex(ValueError, "omit available"):
                check.main()
            measure.assert_not_called()
            with patch("shutil.which", return_value=None):
                self.assertEqual(check.main(), 2)
            os.environ["MXC_CI_VALIDATION_PROFILE"] = "local-linux-integration"
            with self.assertRaisesRegex(ValueError, "concrete deferral"):
                check.main()
            os.environ["MXC_CI_DEFERRED_PROFILES"] = json.dumps(reasons)
            with tempfile.TemporaryDirectory() as empty_jdk, patch.dict(os.environ, {"JAVA_HOME": empty_jdk}):
                with self.assertRaises(FileNotFoundError) as unavailable:
                    check.support.java_support().java_tool("native-image")
            for failure, expected_status in ((FileNotFoundError("missing samples.jsonl"), 1),
                                             (unavailable.exception, 2),
                                             (check.BackendUnavailable("observed backend prerequisite"), 2),
                                             (None, 0)):
                measure.side_effect = failure
                self.assertEqual(check.main(), expected_status)
                report = json.loads(output.getvalue().splitlines()[-1])
                self.assertEqual(report["deferredProfiles"], reasons)
                self.assertEqual(report["validationProfile"], "local-linux-integration")
            os.environ["MXC_CI_BACKEND_PROFILES"] = "[]"
            reasons["bubblewrap"] = "user namespaces unavailable"
            os.environ["MXC_CI_DEFERRED_PROFILES"] = json.dumps(reasons)
            with patch.object(check, "verify_without_backend") as verify:
                self.assertEqual(check.main(), 2)
                os.environ["MXC_CI_VALIDATION_PROFILE"] = "hosted-linux-integration"
                self.assertEqual(check.main(), 0)
                self.assertEqual(verify.call_count, 2)

    def test_registered_performance_guest_selection(self):
        for scope, override, arguments, expected in (
                ("full", None, [], "configured"),
                ("local-linux-integration", None, [], "configured"),
                ("hosted-linux-integration", None, [], "ubi9-micro"),
                ("hosted-linux-integration", "configured", [], "configured"),
                ("hosted-linux-integration", None, ["--backend", "lxc-unprivileged"], "configured"),
                ("local-linux-integration", "configured", ["--lxc-guest", "ubi9-micro"], "ubi9-micro")):
            with self.subTest(scope=scope, override=override, arguments=arguments):
                environment = {"MXC_CI_VALIDATION_PROFILE": scope, "MXC_CI_DEFERRED_PROFILES": "{}",
                               "MXC_CI_BACKEND_PROFILES": '["bubblewrap","lxc-unprivileged","lxc-privileged"]'}
                if override:
                    environment["MXC_PERFORMANCE_LXC_GUEST"] = override
                with (patch.dict(os.environ, environment, clear=True), redirect_stdout(StringIO()),
                      patch.object(check.resource, "getrlimit", return_value=(4096, 4096)),
                      patch("sys.argv", ["check.py", *arguments]), patch.object(check, "run_profile") as measure,
                      patch.object(check.subprocess, "run") as child):
                    self.assertEqual(check.main(), 0)
                    expected_profiles = (["lxc-unprivileged"] if "--backend" in arguments else
                                         ["bubblewrap", "lxc-unprivileged", "lxc-privileged"])
                    self.assertEqual([call.args[0] for call in measure.call_args_list], expected_profiles)
                    self.assertTrue(all(call.args[1].lxc_guest == expected for call in measure.call_args_list))
                    self.assertEqual(child.call_args_list[0].args[0][1:],
                                     ["-m", "unittest", "test_comparison", "test_watchdog"])
                    self.assertEqual(child.call_count, 1 + int(expected == "ubi9-micro"))

    def test_final_guest_checks_control_canonical_receipts(self):
        for problem in ("none", "changed", "leftover"):
            with self.subTest(problem=problem), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                profile = "lxc-unprivileged"
                fixture = root / "fixture"
                fixture.mkdir(mode=0o700)
                output = root / "target/performance" / profile
                output.mkdir(parents=True)
                for name in ("summary.json", "correctness.json"):
                    (output / name).write_text("previous receipt")
                (output / "samples.jsonl").write_text("previous raw samples")
                args = SimpleNamespace(lxc_guest="ubi9-micro", fixture_path=None, baseline=output / "summary.json",
                                       repeat_summary=[], verify_only=False)
                image = {"architecture": "amd64", "lxcArchitecture": "x86_64", "manifestSha256": "0" * 64}
                parity = SimpleNamespace(profile_fixture=lambda *a, **kw: nullcontext((fixture, fixture / "sandbox")))

                def measurement(*arguments):
                    earlier, _, _, pending = arguments[-4:]
                    self.assertEqual(earlier.read_text(), "previous receipt")
                    for name in ("summary.json", "correctness.json"):
                        self.assertFalse((output / name).exists())
                        (pending / name).write_text("this measurement")
                    (output / "samples.jsonl").write_text("raw observation")
                    if problem == "changed":
                        cache = Path(os.environ["LXC_CACHE_PATH"])
                        next(cache.rglob("config-user")).chmod(0o600)
                        next(cache.rglob("config-user")).write_text("different template")
                    if problem == "leftover":
                        (Path(os.environ["LXC_PATH"]) / "unexpected").mkdir()

                with (patch.object(check, "ROOT", root),
                      patch.object(check.support, "candidate", return_value=(None, None, None, None, {"host": {}})),
                      patch.object(check.support, "backend_missing", return_value=None), patch.object(check.support, "workload"),
                      patch.object(check, "sidecar_inventory"), patch.object(check, "measure_profile", side_effect=measurement),
                      patch.object(guest, "signed_rootfs", return_value=(b"test stream", image))):
                    if problem == "none":
                        check.run_profile(profile, args, 1024, parity)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "changed|retained for inspection"):
                            check.run_profile(profile, args, 1024, parity)
                for name in ("summary.json", "correctness.json"):
                    self.assertEqual((output / name).exists(), problem == "none")
                    if problem == "none":
                        self.assertEqual((output / name).read_text(), "this measurement")
                    self.assertEqual(next(output.glob("previous-receipts-*/" + name)).read_text(), "previous receipt")
                self.assertEqual((output / "samples.jsonl").read_text(), "raw observation")
                self.assertEqual(next(output.glob("previous-receipts-*/samples.jsonl")).read_text(), "previous raw samples")

    def test_bad_host_manifest_and_layer_stop_before_use(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(guest, "download", return_value=b"other") as fetch:
            with self.assertRaisesRegex(ValueError, "No pinned"):
                guest.signed_rootfs(Path(temp), "unsupported")
            fetch.assert_not_called()
            with self.assertRaisesRegex(ValueError, "pinned host manifest"):
                guest.signed_rootfs(Path(temp), "x86_64")
            fetch.assert_called_once()
        with self.assertRaisesRegex(ValueError, "differs"):
            guest.verified_blob(b"not", {"digest": "sha256:" + guest.digest(b"yes"), "size": 3})

    def test_private_cache_and_mutation_failures(self):
        for change in ("none", "archive", "extra", "container"):
            with self.subTest(change=change), tempfile.TemporaryDirectory() as temp:
                parent = Path(temp) / "workload"
                parent.mkdir(mode=0o700)
                caller_cache = parent / "callers-cache"
                caller_cache.mkdir()
                marker = caller_cache / "marker"
                marker.write_text("unchanged")
                observed = {"architecture": "amd64", "lxcArchitecture": "x86_64", "manifestSha256": "0" * 64}
                def exercise():
                    with guest.private_guest(parent) as proof:
                        cache = Path(os.environ["LXC_CACHE_PATH"])
                        self.assertNotEqual(cache, caller_cache)
                        directory = cache / "download" / guest.DISTRIBUTION / guest.RELEASE / "amd64/default"
                        archive = directory / "rootfs.tar.xz"
                        self.assertEqual(guest.digest(archive.read_bytes()), proof["archiveSha256"])
                        if change == "archive":
                            archive.chmod(0o600)
                            archive.write_bytes(b"other")
                        if change == "extra":
                            (directory / "excludes").touch()
                        if change == "container":
                            (Path(os.environ["LXC_PATH"]) / "leftover").mkdir()

                with patch.dict(os.environ, {"LXC_CACHE_PATH": str(caller_cache)}), patch.object(
                        guest, "signed_rootfs", return_value=(b"controlled tar", observed)):
                    if change == "none":
                        exercise()
                    else:
                        with self.assertRaisesRegex(RuntimeError, "changed|retained for inspection"):
                            exercise()
                    self.assertEqual(os.environ["LXC_CACHE_PATH"], str(caller_cache))
                store = parent.with_name(parent.name + "-ubi9-containers")
                self.assertEqual((store / "leftover").is_dir(), change == "container")
                self.assertEqual(store.exists(), change == "container")
                self.assertEqual(marker.read_text(), "unchanged")
                self.assertEqual(list(caller_cache.iterdir()), [marker])


if __name__ == "__main__":
    unittest.main()
