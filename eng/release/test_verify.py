"""Check the release handoff cannot bypass a missing or different host result."""

import copy
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

import verify
from evidence import HOSTS


class ReleaseVerificationTests(unittest.TestCase):
    def test_release_pom_comes_from_the_actual_git_commit(self):
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=verify.ROOT, text=True).strip()
        epoch, pom = verify.source_identity(verify.ROOT, commit, "0.2.0")
        self.assertGreater(epoch, 0)
        self.assertIn(b"<version>0.2.0</version>", pom)
        with self.assertRaisesRegex(ValueError, "checkout differs"):
            verify.source_identity(verify.ROOT, "0" * 40, "0.2.0")
        with self.assertRaisesRegex(ValueError, "SDK release version"):
            verify.source_identity(verify.ROOT, commit, "0.1.0")

    def test_aggregate_jar_requires_each_native_manifest_and_its_exact_bytes(self):
        version = "0.2.0"
        fingerprint = verify.runtime_trust.ABI_FINGERPRINT
        audit = {"schemaVersion": 1, "sdkVersion": version, "nativeVersion": verify.PINS["nativeVersion"],
                 "upstreamCommit": verify.PINS["upstreamCommit"], "abiManifestSha256": fingerprint}
        platforms = {"linux-x86_64": ("glibc", "2.38"), "macos-aarch64": ("libSystem", "15.0"),
                     "windows-x86_64": ("win32", "10.0")}
        entries, records, manifests = {}, {}, {}
        for runtime, (family, minimum) in platforms.items():
            relative = "native/" + verify.library_name(runtime)
            license_name = "licenses/mxc/LICENSE"
            payload = {relative: runtime.encode(), license_name: b"MXC license fixture"}
            native_hash = hashlib.sha256(payload[relative]).hexdigest()
            target = verify.PINS["targets"][runtime]
            manifest = {**audit, "runtimeId": runtime, "targetTriple": target,
                        "libc": {"family": family, "minimumVersion": minimum}, "nativeFeatures": [],
                        "systemDependencies": [],
                        "licenses": [{"component": "mxc", "version": verify.PINS["nativeVersion"],
                                      "licenseExpression": "MIT", "noticePath": license_name,
                                      "sourceUrl": "https://example.invalid/LICENSE"}],
                        "files": [{"path": name, "sha256": hashlib.sha256(data).hexdigest(), "executable": False,
                                   "role": "shared-library" if name == relative else "notice"}
                                  for name, data in payload.items()]}
            raw = json.dumps(manifest).encode()
            manifest_hash = hashlib.sha256(raw).hexdigest()
            records[runtime] = {"manifestSha256": manifest_hash, "nativeSha256": native_hash, "targetTriple": target}
            manifests[runtime] = {"manifestSha256": manifest_hash}
            prefix = verify.NATIVE_PREFIX + runtime + "/"
            entries.update({prefix + name: data for name, data in payload.items()})
            entries[prefix + "runtime.json"] = raw
        entries[verify.NATIVE_PREFIX + "expected-runtimes.json"] = json.dumps({**audit, "runtimes": manifests}).encode()

        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            jar = directory / "mxc-0.2.0.jar"
            for attachment in ("sources", "javadoc"):
                with zipfile.ZipFile(directory / f"mxc-0.2.0-{attachment}.jar", "w") as archive:
                    archive.writestr("META-INF/NOTICE", "fixture")

            def check(data):
                with zipfile.ZipFile(jar, "w") as archive:
                    for name, content in data.items():
                        archive.writestr(name, content)
                return verify.verify_jar(jar, version, records)

            embedded, resources, sizes = check(entries)
            self.assertEqual(set(verify.RUNTIMES), set(embedded))
            self.assertEqual(len(entries), resources)
            self.assertEqual(set(verify.RUNTIMES), set(sizes))
            changed = verify.NATIVE_PREFIX + "windows-x86_64/native/mxc_ffi.dll"
            with self.assertRaisesRegex(ValueError, "Embedded runtime file changed"):
                check({**entries, changed: b"different bytes"})
            with self.assertRaisesRegex(ValueError, "Extra or missing native files"):
                check({**entries, "other/mxc_ffi.dll": entries[changed]})

    def test_receipt_binds_the_four_artifacts_and_both_native_images(self):
        version = "0.2.0"
        files = {path.as_posix(): f"{index:064x}" for index, path in enumerate(verify.artifacts(["mxc"], version), 1)}
        resources = 227
        sizes = {runtime: 1024 for runtime in verify.RUNTIMES}
        main_hash, native_hash, manifest_hash = ("a" * 64, "b" * 64, "c" * 64)
        for runtime in verify.RUNTIMES:
            system, cpus = HOSTS[runtime]
            native = {"runtimeId": runtime, "relativePath": "native/" + verify.library_name(runtime),
                      "librarySha256": native_hash}
            record = {"manifestSha256": manifest_hash, "nativeSha256": native_hash}
            modes = {mode: native.copy() for mode in ("classpath", "jpms")}
            receipt = {"candidateVersion": version, "candidateSha256": main_hash, "runtimeId": runtime,
                       "package": verify.GROUP + ":mxc", "emptyMavenRepository": True, "artifacts": files.copy(),
                       "runtimeManifestSha256": manifest_hash, "nativeRelativePath": native["relativePath"],
                       "nativeSha256": native_hash, "host": {"system": system, "cpu": min(cpus)},
                       "evidenceLevel": "matching_cpu_consumer_executed",
                       "executions": [{**native, "mode": mode, "coldAndWarm": True} for mode in ("classpath", "JPMS")],
                       "kotlinExecution": {**native, "mode": "classpath", "coldAndWarm": True},
                       "nativeImageModes": ["classpath", "JPMS"], "nativeImageRuntimeByMode": modes,
                       "nativeImageEvidence": {"loadedRuntimeByMode": copy.deepcopy(modes), "jarSha256": main_hash,
                                               "resourcesPerMode": resources, "resourceBytesByRuntime": sizes.copy(),
                                               "executableBytes": {"classpath": 1, "jpms": 1},
                                               "classpath": "real-sdk-passed", "jpms": "real-sdk-passed",
                                               "executedMxcDescriptorFamilies": 15,
                                               "missingNamedRegistration": "compiled-then-runtime-lookup-failed"}}

            def check(report):
                verify.verify_consumer(report, runtime, version, main_hash, files, record, resources, sizes)

            check(receipt)
            for field, value, description in (
                ("artifacts", {}, "different artifacts"),
                ("runtimeManifestSha256", "0" * 64, "different artifacts"),
                ("host", {"system": system, "cpu": "s390x"}, "mismatched host"),
                ("executions", receipt["executions"][:1], "JVM classpath or JPMS"),
                ("kotlinExecution", {**receipt["kotlinExecution"], "coldAndWarm": False}, "Kotlin"),
                ("nativeImageRuntimeByMode", {"classpath": native}, "Native Image"),
                ("nativeImageEvidence", {**receipt["nativeImageEvidence"], "resourcesPerMode": 1}, "Native Image"),
            ):
                with self.subTest(runtime=runtime, field=field), self.assertRaisesRegex(ValueError, description):
                    check({**receipt, field: value})
