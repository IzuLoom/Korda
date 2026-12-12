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
from check import check_sbom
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

    def test_sbom_resolves_the_verified_external_model_in_its_own_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            pom = Path(temporary) / "mxc-0.2.0.pom"
            pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><version>0.2.0</version></project>')
            jar = pom.with_suffix(".jar")
            with ZipFile(jar, "w") as archive:
                archive.writestr(POM, pom.read_bytes())
                archive.writestr(RUNTIMES, '{"sdkVersion":"0.2.0"}')

            models = []

            def generate_once(model, *, destination):
                models.append(model)
                self.assertEqual(model.read_bytes(), pom.read_bytes())
                self.assertEqual(destination.parent, model.parent)
                destination.mkdir(exist_ok=False)
                output = destination / "maven-product.cdx.json"
                component = {"group": "io.github.izuloom.korda", "name": "mxc", "version": "0.2.0"}
                output.write_text(json.dumps({"metadata": {"component": component}}))
                return output

            with patch("check.generate", side_effect=generate_once):
                check_sbom(jar, pom, "0.2.0")
            self.assertEqual(2, len(models))
            self.assertEqual(models[0], models[1])

            class MavenInputChecked(Exception):
                pass

            def inspect_command(command, **kwargs):
                model = Path(command[command.index("-f") + 1])
                self.assertNotEqual(pom.parent, model.parent)
                self.assertEqual(pom.read_bytes(), model.read_bytes())
                output = Path(next(arg.split("=", 1)[1] for arg in command if arg.startswith("-DoutputDirectory=")))
                self.assertEqual(model.parent, output.parent)
                self.assertIn("-Dmdep.outputFile=" + str(output / "maven-classpath.txt"), command)
                raise MavenInputChecked

            with patch("maven_sbom.subprocess.run", side_effect=inspect_command) as maven:
                with self.assertRaises(MavenInputChecked):
                    check_sbom(jar, pom, "0.2.0")
                pom.write_text(pom.read_text().replace("</project>", "<name>other</name></project>"))
                with self.assertRaisesRegex(ValueError, "Supplied candidate POM differs"):
                    check_sbom(jar, pom, "0.2.0")
                maven.assert_called_once()


if __name__ == "__main__":
    unittest.main()
