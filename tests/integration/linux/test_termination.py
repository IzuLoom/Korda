"""The native replay must observe both live pipes and compare every emitted byte."""
import hashlib
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock

import check


class TerminationReplayTest(unittest.TestCase):
    def test_forced_and_owner_close_replay_observe_both_markers(self):
        for case in ("forced-termination", "container-stop"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as temporary:
                path = Path(temporary)
                requests = path / "requests"
                requests.mkdir()
                (requests / (case + ".json")).write_text("{}")
                markers = {stream: f"termination {stream} ready\n" for stream in ("stdout", "stderr")}
                streams = {stream: marker.encode("ascii") for stream, marker in markers.items()}
                native = {"status": 0, "exitCode": -1, "timedOut": False, "inputBytes": 0, **streams}
                for stream, data in streams.items():
                    native[stream + "Bytes"] = len(data)
                    native[stream + "Sha256"] = hashlib.sha256(data).hexdigest()
                row = {k: v for k, v in native.items() if k not in ("status", "stdout", "stderr")}
                row.update(id=case, transport="pipes", killAfterOutput=markers, stderrSample=markers["stderr"],
                           reason="TERMINATED" if case == "forced-termination" else "CLIENT_CLOSED")
                reference = Mock()
                reference.lifecycle.return_value = 2
                report = {"lifecycleRefusals": [{"request": "{}", "dryRun": False, "status": 2}] * 18, "cases": [row]}
                reference.run.return_value = native
                self.assertEqual(check.replay(reference, path, report)[0]["exitCode"], -1)
                self.assertEqual(reference.run.call_args.kwargs["kill_after_output"], streams)
                reference.run.return_value = dict(native, stderrSha256=hashlib.sha256(b"changed").hexdigest())
                with self.assertRaisesRegex(AssertionError, "stderrSha256"):
                    check.replay(reference, path, report)
                for outcome in ({"exitCode": 0}, {"timedOut": True}):
                    with self.subTest(outcome=outcome):
                        reference.run.return_value = dict(native, **outcome)
                        with self.assertRaisesRegex(AssertionError, "interrupt the live child"):
                            check.replay(reference, path, dict(report, cases=[dict(row, **outcome)]))
                row["killAfterOutput"] = {"stdout": markers["stdout"]}
                reference.run.reset_mock()
                with self.assertRaisesRegex(AssertionError, "readiness"):
                    check.replay(reference, path, report)
                reference.run.assert_not_called()
