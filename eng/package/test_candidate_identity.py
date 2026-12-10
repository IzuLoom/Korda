"""Keep independent SDK consumers attached to the requested artifact cohort."""

import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from candidate_identity import POM, RUNTIMES, verify_candidate
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tests/api"))
import support


class CandidateIdentityTests(unittest.TestCase):
    def test_supplied_inputs_match_the_actual_release_files(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            version = "0-SNAPSHOT"
            pom = root / "mxc.pom"
            pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0">'
                           '<groupId>io.github.izuloom.korda</groupId><artifactId>mxc</artifactId>'
                           '<version>0-SNAPSHOT</version><name>MXC</name></project>')
            jars = []
            for name in ("first", "second"):
                jar = root / (name + ".jar")
                with ZipFile(jar, "w") as archive:
                    archive.writestr(POM, pom.read_bytes())
                    archive.writestr(RUNTIMES, json.dumps({"sdkVersion": version}))
                    archive.writestr("payload.txt", name)
                jars.append(jar)
            expected = hashlib.sha256(jars[0].read_bytes()).hexdigest()
            self.assertEqual(expected, verify_candidate(jars[0], sha256=expected, version=version, pom=pom))
            self.assertEqual(expected, verify_candidate(jars[0]))
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                verify_candidate(jars[1], sha256=expected, version=version, pom=pom)
            with patch.dict(os.environ, MXC_CANDIDATE_JAR=str(jars[1]), MXC_CANDIDATE_SHA256=expected), \
                    patch.object(support, "maven", side_effect=AssertionError("Should reject before Maven resolution")):
                with self.assertRaisesRegex(ValueError, "SHA-256"):
                    support.sdk()
            with self.assertRaisesRegex(ValueError, "versions disagree"):
                verify_candidate(jars[0], version="0.2.0")
            with self.assertRaises(FileNotFoundError):
                verify_candidate(jars[0], pom=root / "absent.pom")
            pom.write_text(pom.read_text().replace("<name>MXC</name>", "<name>Different product metadata</name>"))
            with self.assertRaisesRegex(ValueError, "Supplied candidate POM differs"):
                verify_candidate(jars[0], pom=pom)


if __name__ == "__main__":
    unittest.main()
