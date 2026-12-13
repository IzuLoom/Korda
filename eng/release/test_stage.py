"""Protect the release stage's download-only retry boundary."""

from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import stage


class MavenWrapperPreflightTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.properties = self.root / ".mvn/wrapper/maven-wrapper.properties"
        self.properties.parent.mkdir(parents=True)
        self.properties.write_text("distributionSha256Sum=" + "1" * 64 + "\n", encoding="utf-8")
        self.enterContext(patch.object(stage, "ROOT", self.root))
        self.sleep = self.enterContext(patch.object(stage.time, "sleep"))
        self.execute = self.enterContext(patch.object(stage.subprocess, "run"))
        self.enterContext(patch("builtins.print"))
        self.arguments = [str(stage.maven_wrapper(self.root)), "--version"]

    def reply(self, code, output):
        return subprocess.CompletedProcess(self.arguments, code, stdout=output)

    def test_retries_a_failed_fetch_before_running_a_release_stage(self):
        for output in ("wget: Failed to fetch https://example.invalid/maven.zip\n",
                       'Exception calling "DownloadFile": Remote server error (503)\n'):
            with self.subTest(output=output):
                self.execute.reset_mock()
                self.execute.side_effect = [self.reply(1, output), self.reply(0, "Apache Maven\n")]
                stage.prime_maven_wrapper({"JAVA_HOME": "fixture"})
                self.assertEqual(2, self.execute.call_count)
                for invocation in self.execute.call_args_list:
                    self.assertEqual((self.arguments,), invocation.args)

    def test_persistent_download_errors_stop_after_three_attempts(self):
        self.execute.return_value = self.reply(1, "curl: Failed to fetch https://example.invalid/maven.zip\n")
        with self.assertRaises(subprocess.CalledProcessError):
            stage.prime_maven_wrapper({})
        self.assertEqual(3, self.execute.call_count)
        self.assertEqual([1, 2], [invocation.args[0] for invocation in self.sleep.call_args_list])

    def test_checksum_failure_stops_without_retry(self):
        self.execute.return_value = self.reply(1, "Error: Failed to validate Maven distribution SHA-256\n")
        with self.assertRaises(subprocess.CalledProcessError):
            stage.prime_maven_wrapper({})
        self.execute.assert_called_once()
        self.sleep.assert_not_called()

    def test_missing_checksum_prevents_the_download(self):
        self.properties.write_text("distributionSha256Sum=invalid\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "SHA-256-pinned"):
            stage.prime_maven_wrapper({})
        self.execute.assert_not_called()
