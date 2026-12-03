"""Protect product bundle boundaries and immutable Maven Central reruns."""

import contextlib
import io
import tempfile
import unittest
import zipfile
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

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
