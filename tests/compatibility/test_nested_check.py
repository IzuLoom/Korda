"""Exercise compatibility receipts through real registered dispatcher child processes."""

import functools
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import nested_check
from eng.build import check_task


class NestedCheckTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.jar = self.root / "candidate.jar"
        self.pom = self.root / "candidate.pom"
        self.pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><version>0.2.0</version></project>')
        with zipfile.ZipFile(self.jar, "w") as archive:
            archive.writestr("META-INF/maven/io.github.izuloom.korda/mxc/pom.xml", self.pom.read_bytes())
            archive.writestr("META-INF/korda-mxc/expected-runtimes.json", '{"sdkVersion":"0.2.0"}')
        environment = {"MXC_CANDIDATE_JAR": str(self.jar), "MXC_CANDIDATE_POM": str(self.pom),
                       "MXC_CANDIDATE_VERSION": "0.2.0",
                       "MXC_CANDIDATE_SHA256": hashlib.sha256(self.jar.read_bytes()).hexdigest()}
        self.enterContext(patch.dict(os.environ, environment, clear=True))
        self.enterContext(patch.object(nested_check, "execute", functools.partial(check_task.execute, root=self.root)))
        # These fixtures model the Linux backend profiles from any test host.
        self.enterContext(patch("platform.system", return_value="Linux"))
        self.enterContext(patch("platform.machine", return_value="x86_64"))
        self.enterContext(patch.object(check_task, "prerequisites", return_value={}))
        self.enterContext(patch.object(check_task.os, "geteuid", return_value=1000, create=True))
        for name in nested_check.DEPENDENCIES:
            driver = self.root / check_task.CHECKS[name]["driver"]
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(
                "import json,os,sys\nfrom pathlib import Path\n"
                "env=os.environ\n"
                "Path('received.json').write_text(json.dumps([env['MXC_CI_VALIDATION_PROFILE'],"
                "json.loads(env['MXC_CI_BACKEND_PROFILES']),json.loads(env['MXC_CI_DEFERRED_PROFILES'])]))\n"
                "if env.get('MUTATE_CANDIDATE'): Path(env['MXC_CANDIDATE_JAR']).write_bytes(b'changed')\n"
                "sys.exit(int(env.get('DRIVER_EXIT','0')))\n")

    def results(self):
        results = {"packaged-runtime": 0, "compiled-schema-jvm": 0}
        observed = {}
        for name in nested_check.DEPENDENCIES:
            results[name], observed[name] = nested_check.run_nested(name)
            profile, selected, deferred = json.loads((self.root / "received.json").read_text())
            record = observed[name]
            self.assertTrue(record["started"])
            self.assertEqual((profile, selected, deferred),
                             (record["validationProfile"], record["selectedBackends"], record["deferredBackends"]))
        return results, observed

    def test_strict_full_partial_local_and_hosted_zero_retain_the_actual_scope(self):
        for profile, expected in (("full", (0, "product_verified", True)),
                                  ("local-linux-integration", (0, "local_runnable_cases_executed", False)),
                                  ("hosted-linux-integration", (0, "hosted_runnable_cases_executed", False))):
            with self.subTest(profile=profile):
                os.environ["MXC_CI_VALIDATION_PROFILE"] = profile
                os.environ["MXC_CI_HOSTED_BACKEND_BLOCKERS"] = json.dumps(
                    {"bubblewrap": "namespace permission denied", "lxc-unprivileged": "uid_map permission denied"})
                results, observed = self.results()
                self.assertEqual(expected, nested_check.verdict(profile, False, results, observed))
                aot = observed["mxc-aot"]
                if profile == "full":
                    self.assertEqual(check_task.CHECKS["mxc-aot"]["backends"], aot["selectedBackends"])
                else:
                    self.assertIn("euid=1000", aot["deferredBackends"]["lxc-privileged"])
                    self.assertEqual([] if profile.startswith("hosted") else ["bubblewrap", "lxc-unprivileged"],
                                     aot["selectedBackends"])
                self.assertEqual((0, "mechanism_verified", False),
                                 nested_check.verdict(profile, True, {"packaged-runtime": 0, "compiled-schema-jvm": 0}, {}))

    def test_failures_partial_observations_and_missing_driver_never_attest(self):
        results, observed = self.results()
        del observed["mxc-aot"]
        self.assertEqual((1, "failed", False), nested_check.verdict("full", False, results, observed))
        os.environ["DRIVER_EXIT"] = "17"
        results["mxc-aot"], observed["mxc-aot"] = nested_check.run_nested("mxc-aot")
        self.assertEqual((1, 17), (results["mxc-aot"], observed["mxc-aot"]["driverExit"]))
        (self.root / check_task.CHECKS["mxc-loader"]["driver"]).unlink()
        results["mxc-loader"], observed["mxc-loader"] = nested_check.run_nested("mxc-loader")
        self.assertEqual(2, results["mxc-loader"])
        self.assertFalse(observed["mxc-loader"]["started"])
        self.assertIn("unavailable", observed["mxc-loader"]["reason"])
        self.assertEqual((1, "failed", False), nested_check.verdict("full", False, results, observed))
        self.assertEqual((2, "blocked", False),
                         nested_check.verdict("full", False, {"mxc-loader": 2}, {"mxc-loader": observed["mxc-loader"]}))
        self.assertEqual((1, "failed", False),
                         nested_check.verdict("full", True, {"packaged-runtime": 0, "compiled-schema-jvm": 1}, {}))

    def test_candidate_is_verified_before_and_after_each_dependency(self):
        self.pom.write_text("unrelated POM")
        with self.assertRaisesRegex(ValueError, "POM differs"):
            nested_check.run_nested("mxc-aot")
        self.assertFalse((self.root / "received.json").exists())
        with zipfile.ZipFile(self.jar) as archive:
            self.pom.write_bytes(archive.read("META-INF/maven/io.github.izuloom.korda/mxc/pom.xml"))
        os.environ["MUTATE_CANDIDATE"] = "1"
        with self.assertRaisesRegex(ValueError, "SHA-256 differs"):
            nested_check.run_nested("mxc-aot")
        self.assertTrue((self.root / "received.json").is_file())
