"""Exercise migrated release CLIs from an unrelated, untrusted data checkout."""

import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
MAVEN = "{http://maven.apache.org/POM/4.0.0}"


class ReleaseControlTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.checkout = Path(temporary.name)
        self.git("init", "--quiet", "--initial-branch=mxc")
        self.git("config", "user.name", "CI fixture")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        header = '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
        self.reactor = header + '<artifactId>reactor</artifactId><version>0-SNAPSHOT</version>' \
            '<modules><module>modules/mxc</module></modules></project>'
        (self.checkout / "pom.xml").write_text(self.reactor)
        self.pom = self.checkout / "modules/mxc/pom.xml"
        self.pom.parent.mkdir(parents=True)
        self.pom.write_text(header + '<groupId>io.github.izuloom.korda</groupId>'
                           '<artifactId>mxc</artifactId><version>0-SNAPSHOT</version></project>')
        (self.checkout / "products.json").write_text(json.dumps({"mxc": {"packages": ["mxc"]}}))
        malicious = self.checkout / "eng/release/check_release_pom.py"
        malicious.parent.mkdir(parents=True)
        malicious.write_text('from pathlib import Path\nPath("UNTRUSTED_CONTROL_RAN").write_text("bad")\n')
        self.git("add", ".")
        self.git("commit", "--quiet", "-m", "isolated data fixture")

    def git(self, *arguments):
        return subprocess.check_output(["git", *arguments], cwd=self.checkout, text=True).strip()

    def command(self, path, *arguments):
        return subprocess.run([sys.executable, str(ROOT / "eng/release" / path), *arguments],
                              cwd=self.checkout, text=True, capture_output=True)

    def test_trusted_stamper_ignores_controls_in_the_tagged_checkout(self):
        result = self.command("check_release_pom.py", "mxc", "0.2.37")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("0.2.37", ET.parse(self.pom).getroot().findtext(MAVEN + "version"))
        self.assertEqual(self.reactor, (self.checkout / "pom.xml").read_text())
        self.assertFalse((self.checkout / "UNTRUSTED_CONTROL_RAN").exists())
        before = self.pom.read_bytes()
        timestamp = self.pom.stat().st_mtime_ns
        repeated = self.command("check_release_pom.py", "mxc", "0.2.37")
        self.assertEqual(0, repeated.returncode, repeated.stderr)
        self.assertEqual(before, self.pom.read_bytes())
        self.assertEqual(timestamp, self.pom.stat().st_mtime_ns)
        wrong = self.command("check_release_pom.py", "mxc", "0.2.36")
        self.assertNotEqual(0, wrong.returncode)
        self.assertIn("restamp", wrong.stderr)
        self.assertEqual(before, self.pom.read_bytes())

    def test_cli_rejects_stamp_after_generation_without_mutating_any_input(self):
        output = self.pom.parent / "target/native-runtime/linux-x86_64/runtime.json"
        output.parent.mkdir(parents=True)
        output.write_text('{"sdkVersion":"0-SNAPSHOT"}')
        before = self.pom.read_bytes()
        result = self.command("check_release_pom.py", "mxc", "0.2.37")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("before native manifests", result.stderr)
        self.assertEqual(before, self.pom.read_bytes())
        self.assertEqual('{"sdkVersion":"0-SNAPSHOT"}', output.read_text())

    def test_release_entrypoints_can_load_from_an_independent_checkout(self):
        for name in ("check_release_pom", "product_release", "release_tag", "release_notes", "sync_product_choices"):
            result = self.command(name + ".py", "--help")
            with self.subTest(command=name):
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("usage:", result.stdout)
                self.assertFalse((self.checkout / "UNTRUSTED_CONTROL_RAN").exists())

    def test_legacy_release_only_allows_read_only_commands(self):
        # Guards run before collection/build/tag/network work. These subprocesses
        # cannot mutate remote refs or upload an artifact.
        for operation in ("collect", "bundle", "publish", "rehearse"):
            with self.subTest(operation=operation):
                result = self.command("product_release.py", operation, "mxc", "0.1.0", "candidate")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("read-only", result.stderr)
                self.assertFalse((self.checkout / "candidate").exists())
