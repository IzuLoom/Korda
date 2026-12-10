"""Keep correctness-only artifacts and repeated copies out of timed comparisons."""
import copy
import json
from pathlib import Path
import tempfile
import unittest

from check import record_decoder_threads
from resources import compare_baseline


def receipt(value, *, raw=None):
    jar = "1" * 64
    record = {"backend": "bubblewrap", "conditions": {"cpu": "test"}, "sourceCommit": "2" * 40,
              "candidateSha256": jar, "jarSha256": jar, "policySha256": "3" * 64,
              "backendParity": {"bubblewrap/" + mode: {"status": "passed", "positiveBackendAcceptance": True}
                                for mode in ("jvm", "native-image")},
              "series": {"jvm/startup/empty": {"latencyNanos": {"count": 50, "p95": value}}}}
    if raw is not None:
        record["samplesSha256"] = raw
    return record


class ComparisonTest(unittest.TestCase):
    def test_decoder_sampling_preserves_unobserved_modes_and_thread_limit(self):
        decoder = {"XZ_DEFAULTS": "-T1", "maxObservedThreadsByMode": {}}
        for mode, maximum in (("jvm", 1), ("native-image", 0), ("native", 1)):
            record_decoder_threads(decoder, mode, maximum)
        self.assertEqual(decoder["maxObservedThreadsByMode"], {"jvm": 1, "native-image": None, "native": 1})
        with self.assertRaisesRegex(AssertionError, "native-image.*exceeded"):
            record_decoder_threads(decoder, "native-image", 2)

    def compare(self, base, current, *repeats):
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "summary.json"
            file.write_text(json.dumps(base))
            return compare_baseline(dict(current, repeatRuns=repeats), file)

    def test_distinct_complete_runs_can_confirm_a_regression(self):
        report = self.compare(receipt(100), receipt(150), receipt(170), receipt(152))
        self.assertEqual(report["repetitions"], 3)
        self.assertTrue(report["regressions"]["jvm/startup/empty/latencyNanos"]["investigate"])

    def test_lxc_comparison_keeps_decoder_settings_and_excludes_sampling_coverage(self):
        base, current = receipt(100), receipt(110)
        for run in (base, current):
            run["backend"] = "lxc-unprivileged"
            run["backendParity"] = {key.replace("bubblewrap", run["backend"]): lane
                                    for key, lane in run["backendParity"].items()}
            run["conditions"]["lxcConfiguration"] = {"defaultConfigSha256": "4" * 64}
            run["conditions"]["rootfsDecoder"] = {"XZ_DEFAULTS": "-T1", "XZ_OPT": None,
                                                 "maxObservedThreadsByMode": {"jvm": 1, "native-image": 1, "native": 1}}
        decoder = current["conditions"]["rootfsDecoder"]
        decoder["maxObservedThreadsByMode"]["native-image"] = None
        self.assertEqual(self.compare(base, current)["status"], "compared")
        self.assertIsNone(decoder["maxObservedThreadsByMode"]["native-image"])
        del base["conditions"]["rootfsDecoder"]["maxObservedThreadsByMode"]
        self.assertEqual(self.compare(base, current)["status"], "compared")
        for key in ("XZ_DEFAULTS", "XZ_OPT"):
            changed = copy.deepcopy(current)
            changed["conditions"]["rootfsDecoder"][key] = "-T2"
            self.assertEqual(self.compare(base, changed)["status"], "conditions_differ")
        decoder["maxObservedThreadsByMode"]["native-image"] = 3
        with self.assertRaisesRegex(ValueError, "exceeded"):
            self.compare(base, current)

    def test_comparison_requires_measurements_matching_candidate_backend_and_counts(self):
        valid = receipt(110)
        for field, changed in (("series", {}), ("candidateSha256", "f" * 64), ("backendParity", {}),
                               ("series", {"other": {"latencyNanos": {"count": 50, "p95": 100}}}),
                               ("series", {"jvm/startup/empty": {"latencyNanos": {"count": 1, "p95": 100}}})):
            with self.subTest(field=field, value=changed), self.assertRaises(ValueError):
                self.compare(dict(receipt(100), **{field: changed}), valid)

    def test_copying_legacy_aggregates_or_current_raw_measurements_does_not_add_runs(self):
        repeat = receipt(180)
        with self.assertRaisesRegex(ValueError, "reuse"):
            self.compare(receipt(100), receipt(150), repeat, copy.deepcopy(repeat))
        ancillary_change = copy.deepcopy(repeat)
        ancillary_change["series"]["jvm/startup/empty"]["processResources"] = {"elapsedNanos": 1234}
        with self.assertRaisesRegex(ValueError, "reuse"):
            self.compare(receipt(100), receipt(150), repeat, ancillary_change)
        with self.assertRaisesRegex(ValueError, "reuse"):
            self.compare(receipt(100), receipt(150), receipt(180, raw="a" * 64), receipt(181, raw="a" * 64))
