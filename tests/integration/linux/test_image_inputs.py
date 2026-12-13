"""Regression for the cache gate, using a counted local compiler fixture."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest

from check import IMAGE_FLAGS, PROFILES, complete_host_lane, native_image


class ImageInputsTest(unittest.TestCase):
    def test_full_host_receipt_requires_positive_observations_for_all_six_lanes(self):
        passed = {"status": "passed", "positiveBackendAcceptance": True}
        lanes = {profile + "/" + mode: passed for profile in PROFILES for mode in ("jvm", "native-image")}
        self.assertTrue(complete_host_lane(lanes))
        for profile in PROFILES:
            self.assertFalse(complete_host_lane({k: v for k, v in lanes.items() if k.startswith(profile + "/")}))
        for result in ({"status": "passed", "positiveBackendAcceptance": False},
                       {"status": "deferred", "reason": "Host lacks required permissions"}):
            self.assertFalse(complete_host_lane({**lanes, "lxc-privileged/jvm": result}))

    def test_only_matching_inputs_and_binary_are_reused(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            compiler = root / "image-compiler"
            compiler.write_text('''#!/usr/bin/python3
from pathlib import Path
import sys
home = Path(__file__).parent
if sys.argv[1:] == ["--version"]:
    print((home / "version").read_text())
else:
    with (home / "builds").open("a") as count:
        count.write("build\\n")
    binary = Path(sys.argv[-1])
    binary.write_bytes(b"#!/bin/sh\\nexit 0\\n")
    binary.chmod(0o700)
    if (home / "fail").exists():
        sys.exit(1)
''')
            compiler.chmod(0o700)
            version = root / "version"
            version.write_text("compiler 1")
            src = root / "Main.java"
            src.write_text("// original")
            product = root / "sdk.jar"
            library = root / "dependency.jar"
            classes = root / "classes"
            classes.mkdir()
            bytecode = classes / "Main.class"
            bytecode.write_bytes(b"original class")
            product.write_bytes(b"original product")
            library.write_bytes(b"original library")
            cp = [classes, product, library]

            def build(flags=IMAGE_FLAGS):
                return native_image(compiler, [src], product, os.pathsep.join(map(str, cp)), root,
                                    main_class="example.Main", name="test-image", flags=flags)

            def count():
                return len((root / "builds").read_text().splitlines())

            image = build()
            self.assertEqual(build(), image)
            self.assertEqual(count(), 1)
            image.write_bytes(b"different executable")
            self.assertEqual(build(), image)
            self.assertEqual(count(), 2)
            (image.parent / "image-inputs.json").write_text("truncated")
            build()
            self.assertEqual(count(), 3)
            image.chmod(0o600)
            build()
            self.assertEqual(count(), 4)
            for path in (src, bytecode, library, product, version, compiler):
                previous = image
                with path.open("ab") as stream:
                    stream.write(b"\n# changed\n")
                image = build()
                self.assertNotEqual(image, previous)
            self.assertEqual(count(), 10)
            cp.reverse()
            reordered = build()
            self.assertNotEqual(reordered, image)
            new_flags = [*IMAGE_FLAGS, "--changed-option"]
            varied = build(new_flags)
            self.assertNotEqual(varied, reordered)
            self.assertEqual(count(), 12)
            receipt = json.loads((varied.parent / "image-inputs.json").read_text())
            self.assertEqual(receipt["inputs"]["flags"], new_flags)
            self.assertEqual(receipt["imageSha256"], hashlib.sha256(varied.read_bytes()).hexdigest())
            # Keep the same inputs and demand a rebuild. A compiler that emits
            # a file but exits unsuccessfully cannot turn the old receipt green.
            varied.write_bytes(b"corrupt again")
            (root / "fail").touch()
            with self.assertRaises(RuntimeError):
                build(new_flags)
            self.assertEqual(varied.read_bytes(), b"corrupt again")
            self.assertEqual(count(), 13)
            (root / "fail").unlink()
            self.assertEqual(build(new_flags), varied)
            self.assertEqual(count(), 14)


if __name__ == "__main__":
    unittest.main()
