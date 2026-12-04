"""Bind the narrow Java analysis exception to both immutable event footprints."""

import json
from pathlib import Path
import sys
import unittest

CI = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(CI))
sys.path.insert(0, str(CI / "tests"))
import plan
import registry
import test_routing as routing_fixtures


class JavaMetadataTransitionTests(unittest.TestCase):
    def setUp(self):
        # Reuse only the temporary-Git setup, not its test-case inheritance.
        self.fixture = routing_fixtures.RoutingTests()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)

    def assert_normal_java(self, result):
        self.assertEqual([], result["codeql_retirements"])
        self.assertIn("java-kotlin", result["codeql_languages"])

    def test_deleting_last_ordinary_java_or_kotlin_input_cannot_restore_the_exception(self):
        for suffix in ("java", "kt", "kts"):
            with self.subTest(suffix=suffix):
                self.fixture.git("reset", "--hard", "--quiet", self.fixture.base)
                name = "tests/consumer/java/Removed." + suffix
                self.fixture.write(name, "class Removed {}\n")
                before = self.fixture.commit()
                (self.fixture.root / name).unlink()
                after = self.fixture.commit()
                result = self.fixture.selected(before, after, event="pull_request")
                self.assertEqual([name], result["changed_paths"])
                self.assertTrue(registry.reviewed_java_metadata(after, registry.files_at(after)))
                self.assert_normal_java(result)

    def test_restoring_metadata_bytes_mode_or_path_cannot_hide_the_transition(self):
        package = "modules/mxc/src/main/java/io/github/izuloom/korda/mxc/package-info.java"
        for mutation in ("bytes", "mode", "path", "symlink"):
            with self.subTest(mutation=mutation):
                self.fixture.git("reset", "--hard", "--quiet", self.fixture.base)
                path = self.fixture.root / package
                approved = path.read_text()
                if mutation == "bytes":
                    path.write_text(approved + "\nclass Hidden {}\n")
                elif mutation == "mode":
                    path.chmod(0o755)
                elif mutation == "path":
                    path.rename(path.with_name("Relocated.java"))
                else:
                    path.unlink()
                    path.symlink_to("../../../../module-info.java")
                before = self.fixture.commit()
                self.fixture.git("checkout", self.fixture.base, "--", package)
                path.with_name("Relocated.java").unlink(missing_ok=True)
                after = self.fixture.commit()
                self.assertFalse(registry.reviewed_java_metadata(before, registry.files_at(before)))
                self.assertTrue(registry.reviewed_java_metadata(after, registry.files_at(after)))
                self.assert_normal_java(self.fixture.selected(before, after, event="pull_request"))

    def test_first_push_uses_the_real_mxc_ancestor_language_footprint(self):
        extra = "tests/consumer/kotlin/Removed.kt"
        self.fixture.write(extra, "class Removed\n")
        before = self.fixture.commit()
        self.fixture.git("update-ref", "refs/remotes/origin/mxc", before)
        (self.fixture.root / extra).unlink()
        after = self.fixture.commit()
        result = plan.plan_checks("0" * 40, after, event="push")
        self.assertEqual(before, result["stage_comparison"]["before"]["commit"])
        self.assertEqual(after, result["stage_comparison"]["head"]["commit"])
        self.assert_normal_java(result)

    def test_deleting_the_entire_language_population_keeps_normal_analysis(self):
        for first_push in (False, True):
            with self.subTest(first_push=first_push):
                self.fixture.git("reset", "--hard", "--quiet", self.fixture.base)
                self.fixture.write("tests/consumer/java/Removed.java", "class Removed {}\n")
                self.fixture.write("tests/consumer/kotlin/Removed.kt", "class Removed\n")
                self.fixture.write("tests/consumer/kotlin/Removed.kts", "println(1)\n")
                before = self.fixture.commit()
                self.fixture.git("update-ref", "refs/remotes/origin/mxc", before)
                for name in registry.files_at(before):
                    if name.endswith(registry.JAVA_SUFFIXES):
                        (self.fixture.root / name).unlink()
                after = self.fixture.commit()
                self.assertFalse(any(name.endswith(registry.JAVA_SUFFIXES) for name in registry.files_at(after)))
                result = plan.plan_checks("0" * 40 if first_push else before,
                                          after, event="push" if first_push else "pull_request")
                self.assertEqual(before, result["stage_comparison"]["before"]["commit"])
                self.assert_normal_java(result)

    def test_unchanged_exact_language_footprint_still_allows_native_and_python_work(self):
        for first_push in (False, True):
            with self.subTest(first_push=first_push):
                self.fixture.git("reset", "--hard", "--quiet", self.fixture.base)
                self.fixture.git("update-ref", "refs/remotes/origin/mxc", self.fixture.base)
                self.fixture.write("eng/native/build.py", "# Controlled native producer input.\n")
                self.fixture.write("tests/native/probe.c", "int probe(void) { return 0; }\n")
                after = self.fixture.commit()
                result = plan.plan_checks("0" * 40 if first_push else self.fixture.base,
                                          after, event="push" if first_push else "pull_request")
                self.assertEqual([registry.RETIRED_JAVA_CONFIGURATION], result["codeql_retirements"])
                self.assertEqual(["actions", "python"], result["codeql_languages"])
                self.assertEqual(self.fixture.base, result["stage_comparison"]["before"]["commit"])

    def test_final_verifier_rejects_retirement_forged_after_java_deletion(self):
        name = "tests/consumer/java/Removed.java"
        self.fixture.write(name, "class Removed {}\n")
        before = self.fixture.commit()
        (self.fixture.root / name).unlink()
        after = self.fixture.commit()
        result = self.fixture.selected(before, after, event="pull_request")
        self.assert_normal_java(result)
        forged = json.loads(json.dumps(result))
        forged["codeql_languages"] = ["actions", "python"]
        forged["codeql_retirements"] = [registry.RETIRED_JAVA_CONFIGURATION]
        forged["job_plan"] = registry.jobs_for("pull_request", forged["lanes"], forged["codeql_languages"])
        with self.assertRaisesRegex(ValueError, "independently verified"):
            self.fixture.verify_declared_plan(forged, before, after)


if __name__ == "__main__":
    unittest.main()
