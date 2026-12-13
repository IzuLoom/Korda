"""Candidate input checks at the independent consumer and schema entrypoints."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

from support import ROOT, candidate


class CandidateInputsTest(unittest.TestCase):
    def test_schema_rejects_partial_candidate_identity(self):
        names = ("MXC_CANDIDATE_JAR", "MXC_CANDIDATE_SHA256", "MXC_CANDIDATE_VERSION", "MXC_CANDIDATE_POM")
        clean = {key: value for key, value in os.environ.items() if key not in names}
        for field in names:
            with self.subTest(field=field):
                environment = dict(clean, **{field: "" if field == "MXC_CANDIDATE_JAR" else "supplied"})
                result = subprocess.run([sys.executable, ROOT / "tests/schema/check.py", "--jvm-only"],
                                        cwd=ROOT, env=environment, capture_output=True, text=True, timeout=15)
                self.assertEqual(result.returncode, 1)
                self.assertIn("requires MXC_CANDIDATE_JAR", result.stderr)

    def test_matching_and_mismatched_declared_cohorts(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            jar = work / "product.jar"
            pom = work / "product.pom"
            model = (b'<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
                     b'<groupId>io.github.izuloom.korda</groupId><artifactId>mxc</artifactId>'
                     b'<version>0-SNAPSHOT</version></project>')
            pom.write_bytes(model)
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
                archive.writestr("META-INF/maven/io.github.izuloom.korda/mxc/pom.xml", model)
                archive.writestr("META-INF/korda-mxc/expected-runtimes.json", '{"sdkVersion":"0-SNAPSHOT"}')
            sha = hashlib.sha256(jar.read_bytes()).hexdigest()
            args = argparse.Namespace(candidate_jar=jar, candidate_sha256=sha, candidate_version="0-SNAPSHOT",
                                      candidate_pom=pom)
            self.assertEqual(candidate(args, work).sha256, sha)
            mismatch = work / "different.pom"
            mismatch.write_bytes(model.replace(b'</project>', b'<description>different POM</description></project>'))
            for field, value, message in (("sha256", "0" * 64, "SHA-256"), ("version", "0.2.0", "versions disagree"),
                                          ("pom", mismatch, "POM differs")):
                with self.subTest(field=field):
                    changed = argparse.Namespace(**vars(args))
                    setattr(changed, "candidate_" + field, value)
                    with self.assertRaisesRegex(ValueError, message):
                        candidate(changed, work)
                    environment = dict(os.environ, MXC_CANDIDATE_JAR=str(jar), MXC_CANDIDATE_SHA256=sha,
                                       MXC_CANDIDATE_POM=str(pom), MXC_CANDIDATE_VERSION="0-SNAPSHOT")
                    environment["MXC_CANDIDATE_" + field.upper()] = str(value)
                    result = subprocess.run([sys.executable, ROOT / "tests/schema/check.py", "--jvm-only"],
                                            cwd=ROOT, env=environment, capture_output=True, text=True, timeout=15)
                    self.assertEqual(result.returncode, 1)
                    self.assertIn(message, result.stderr)


if __name__ == "__main__":
    unittest.main()
