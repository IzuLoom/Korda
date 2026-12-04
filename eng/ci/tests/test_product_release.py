"""Protect product bundle boundaries and immutable Maven Central reruns."""

import contextlib
import io
import tempfile
import unittest
import zipfile
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from product_release import GROUP_PATH, SIDECARS, artifacts, upload, validate_bundle, verify_public


class ProductReleaseTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.candidate = self.directory / "candidate"
        self.version = "1.2.3"
        self.files = artifacts(["example-core", "example-api"], self.version)
        self.payloads = {}
        for path in self.files:
            payload = path.name.encode("ascii")
            target = self.candidate / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(payload)
            self.payloads[path] = payload

    def bundle(self, *, exclude=None, additions=None):
        bundle = self.directory / "central-bundle.zip"
        with zipfile.ZipFile(bundle, "w") as archive:
            for path, payload in self.payloads.items():
                if path != exclude:
                    archive.writestr(path.as_posix(), payload)
                for sidecar in SIDECARS:
                    value = b"-----BEGIN PGP SIGNATURE-----" if sidecar == ".asc" else b"digest"
                    archive.writestr(path.as_posix() + sidecar, value)
            for path, payload in (additions or {}).items():
                archive.writestr(path, payload)
        return bundle

    def test_bundle_contains_all_packages_and_only_the_registered_product(self):
        validate_bundle(self.bundle(), self.candidate, self.files)
        with self.assertRaisesRegex(ValueError, "exactly the selected artifacts"):
            validate_bundle(self.bundle(exclude=next(iter(self.files))), self.candidate, self.files)
        with self.assertRaisesRegex(ValueError, "exactly the selected artifacts"):
            validate_bundle(self.bundle(additions={"another-product.jar": b"unrelated"}), self.candidate, self.files)

    def test_modified_candidate_jar_is_rejected_even_with_complete_file_list(self):
        bundle = self.bundle()
        jar = next(path for path in self.files if path.name.endswith(".jar"))
        (self.candidate / jar).write_bytes(b"modified")
        with self.assertRaisesRegex(ValueError, "differs from tested artifact"):
            validate_bundle(bundle, self.candidate, self.files)

    def test_product_upload_sends_one_bundle_then_waits_for_that_deployment(self):
        deployment = "b4051985-16fc-4039-95c4-83f0e54fe913"
        replies = [deployment, '{"deploymentState":"PUBLISHING"}', '{"deploymentState":"PUBLISHED"}']
        credentials = {"CENTRAL_USERNAME": "fixture", "CENTRAL_PASSWORD": "fixture"}
        with patch.dict("os.environ", credentials), patch("product_release.time.sleep"), \
                patch("product_release.subprocess.check_output", side_effect=replies) as transport, \
                contextlib.redirect_stdout(io.StringIO()):
            upload("example", self.version, Path("central-bundle.zip"))
        first, *polls = [call.args[0] for call in transport.call_args_list]
        self.assertEqual(first[first.index("--form") + 1], "bundle=@central-bundle.zip;type=application/octet-stream")
        self.assertTrue(first[-1].endswith("/upload?name=example-v1.2.3&publishingType=AUTOMATIC"))
        self.assertEqual(len(polls), 2)
        for poll in polls:
            self.assertEqual(poll[poll.index("--request") + 1], "POST")
            self.assertTrue(poll[-1].endswith("/status?id=" + deployment))

    def test_only_complete_identical_public_product_can_be_reused(self):
        # Simulate curl fetching immutable Central files from a progressively populated registry.
        relative_paths = {p.relative_to(GROUP_PATH).as_posix(): p for p in self.files}
        public = {}

        def fetch(arguments, *, text):
            relative = arguments[-1].split("/test-registry/", 1)[1]
            path = relative_paths[relative]
            if path not in public:
                return "404"
            Path(arguments[arguments.index("--output") + 1]).write_bytes(public[path])
            return "200"

        args = Namespace(command="status", candidate=self.candidate)
        with patch.dict("os.environ", {"REGISTRY": "https://example.invalid/test-registry"}), \
             patch("product_release.subprocess.check_output", side_effect=fetch):
            with contextlib.redirect_stdout(io.StringIO()) as out:
                verify_public(args, {}, self.files)
            self.assertEqual(out.getvalue().strip(), "missing")

            first = next(iter(self.files))
            public[first] = self.payloads[first]
            with self.assertRaisesRegex(ValueError, "Only part of the product is public"):
                verify_public(args, {}, self.files)

            public.update(self.payloads)
            with contextlib.redirect_stdout(io.StringIO()) as out:
                verify_public(args, {}, self.files)
            self.assertEqual(out.getvalue().strip(), "published")

            public[first] += b"collision"
            with self.assertRaisesRegex(ValueError, "differs from the tested candidate"):
                verify_public(args, {}, self.files)


class SdkPublicReadbackTests(unittest.TestCase):
    """Controlled driver outcomes exercise CI dispatch, not real SDK acceptance."""

    def setUp(self):
        import product_release as release
        self.release = release
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.downloaded = self.directory / "downloaded"
        self.version = "0.0.73"
        self.source = "a" * 40
        self.files = release.artifacts(["mxc"], self.version)
        for path in self.files:
            destination = self.downloaded / path
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(path.name.encode())
        self.control = self.directory / "trusted"
        runner = self.control / "eng/ci/run.py"
        runner.parent.mkdir(parents=True)
        runner.write_text("raise SystemExit(2)\n")
        controls = patch.object(release, "CONTROL_ROOT", self.control)
        controls.start()
        self.addCleanup(controls.stop)

    def receipt(self, environment):
        return {
            "protocol": 1, "product": "mxc", "version": environment["MXC_CANDIDATE_VERSION"],
            "source_commit": environment["MXC_CANDIDATE_SOURCE"],
            "main_jar_sha256": environment["MXC_CANDIDATE_SHA256"],
            "repository": environment["MXC_CANDIDATE_REPOSITORY"],
            "integration_verified": True, "executed_modes": ["classpath", "jpms"],
        }

    def execute(self, **options):
        return self.release.run_sdk_consumer("mxc", self.version, self.source,
                                             self.downloaded, self.files, **options)

    def test_downloaded_candidate_is_passed_to_trusted_real_jvm_gate_with_receipt(self):
        import json
        from types import SimpleNamespace

        def consumer(command, *, cwd, env):
            self.assertEqual(self.control, cwd)
            self.assertEqual([str(self.control / "eng/ci/run.py"), "--check", "mxc-jvm-tests"], command[1:])
            self.assertEqual("1", env["MXC_CANDIDATE_PROTOCOL"])
            self.assertEqual(str(self.downloaded.resolve()), env["MXC_CANDIDATE_REPOSITORY"])
            self.assertEqual(self.version, env["MXC_CANDIDATE_VERSION"])
            self.assertEqual(self.source, env["MXC_CANDIDATE_SOURCE"])
            result = Path(env["MXC_CANDIDATE_RESULT"])
            self.assertFalse(result.exists())
            result.write_text(json.dumps(self.receipt(env)))
            return SimpleNamespace(returncode=0)

        with patch.object(self.release.subprocess, "run", side_effect=consumer):
            self.execute()

    def test_missing_real_driver_or_receipt_is_blocked(self):
        from types import SimpleNamespace
        # A real subprocess exercises the trusted fixture's unavailable-driver
        # exit code. This controlled script is not a production JVM consumer.
        with self.assertRaises(self.release.BlockedVerification):
            self.execute()
        with patch.object(self.release.subprocess, "run", return_value=SimpleNamespace(returncode=0)), \
                self.assertRaisesRegex(self.release.BlockedVerification, "acknowledge"):
            self.execute()

    def test_failed_consumer_and_mismatched_or_incomplete_receipts_fail(self):
        import json
        from types import SimpleNamespace
        with patch.object(self.release.subprocess, "run", return_value=SimpleNamespace(returncode=1)), \
                self.assertRaisesRegex(ValueError, "failed with exit"):
            self.execute()
        changes = [
            {"protocol": True}, {"protocol": 2}, {"product": "other"}, {"version": "0.2.0"},
            {"source_commit": "b" * 40}, {"main_jar_sha256": "0" * 64},
            {"repository": str(self.directory / "rebuilt")}, {"integration_verified": False},
            {"executed_modes": ["classpath"]}, {"executed_modes": ["classpath", "classpath", "jpms"]},
            {"executed_modes": [1, "jpms"]},
            {"unexpected": True},
        ]
        for change in changes:
            def consumer(command, *, cwd, env):
                result = self.receipt(env)
                result.update(change)
                Path(env["MXC_CANDIDATE_RESULT"]).write_text(json.dumps(result))
                return SimpleNamespace(returncode=0)
            with self.subTest(change=change), patch.object(self.release.subprocess, "run", side_effect=consumer), \
                    self.assertRaises(ValueError):
                self.execute()

    def test_duplicate_receipt_keys_fail(self):
        import json
        from types import SimpleNamespace
        def consumer(command, *, cwd, env):
            data = json.dumps(self.receipt(env)).replace('"protocol": 1', '"protocol": 1, "protocol": 1')
            Path(env["MXC_CANDIDATE_RESULT"]).write_text(data)
            return SimpleNamespace(returncode=0)
        with patch.object(self.release.subprocess, "run", side_effect=consumer), \
                self.assertRaisesRegex(ValueError, "Duplicate key"):
            self.execute()

    def test_all_four_public_artifacts_are_rechecked_after_the_consumer(self):
        import json
        from types import SimpleNamespace
        for path in self.files:
            original = (self.downloaded / path).read_bytes()
            def consumer(command, *, cwd, env):
                Path(env["MXC_CANDIDATE_RESULT"]).write_text(json.dumps(self.receipt(env)))
                (self.downloaded / path).write_bytes(original + b"changed")
                return SimpleNamespace(returncode=0)
            with self.subTest(path=path), patch.object(self.release.subprocess, "run", side_effect=consumer), \
                    self.assertRaisesRegex(ValueError, "modified the downloaded"):
                self.execute()
            (self.downloaded / path).write_bytes(original)

    def test_sdk_readback_ignores_smoke_and_cannot_fall_back_after_failure(self):
        import shutil
        def fetched(registry, candidate, files, downloaded):
            for path in files:
                (downloaded / path).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(self.downloaded / path, downloaded / path)
            return "published"
        args = Namespace(command="verify", candidate=self.downloaded, product="mxc", version=self.version)
        with patch.object(self.release, "readback", side_effect=fetched), \
                patch.object(self.release, "source_commit", return_value=self.source), \
                patch.object(self.release, "run_sdk_consumer", side_effect=ValueError("consumer failed")) as consumer, \
                patch.object(self.release.subprocess, "check_output") as direct_jar, \
                self.assertRaisesRegex(ValueError, "consumer failed"):
            verify_public(args, {"packages": ["mxc"], "smoke": {"mxc": "Hello, World!"}}, self.files)
        consumer.assert_called_once()
        direct_jar.assert_not_called()

    def test_legacy_route_requires_exact_source_version_and_every_audited_hash(self):
        release = self.release
        legacy = release.artifacts(["mxc"], "0.1.0")
        with self.assertRaisesRegex(ValueError, "exact audited source"):
            release.readback_route("mxc", "0.1.0", self.source, legacy, self.downloaded)
        with patch.object(release, "sha256", return_value="0" * 64), \
                self.assertRaisesRegex(ValueError, "immutable audited fingerprint"):
            release.readback_route("mxc", "0.1.0", release.LEGACY_SOURCE, legacy, self.downloaded)
        # Controlled fingerprints verify route selection only; real immutable
        # public byte evidence remains the pinned Design publication audit.
        with patch.object(release, "sha256", side_effect=lambda path: release.LEGACY_HASHES[path.name]):
            self.assertEqual("immutable-hello", release.readback_route(
                "mxc", "0.1.0", release.LEGACY_SOURCE, legacy, self.downloaded))
        for version in ("0.0.73", "0.1.1", "0.2.0", "1.0.0"):
            with self.subTest(version=version):
                self.assertEqual("sdk", release.readback_route(
                    "mxc", version, release.LEGACY_SOURCE, release.artifacts(["mxc"], version), self.downloaded))
        with self.assertRaisesRegex(ValueError, "exactly"):
            release.readback_route("mxc", "0.1.0", release.LEGACY_SOURCE,
                                   {**legacy, Path("extra.jar"): Path("extra.jar")}, self.downloaded)
