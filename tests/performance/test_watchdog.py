"""A long batch may progress, while chatter or missing benchmark waves must fail."""
import os
from pathlib import Path
import sys
import unittest

from resources import run_sampled
from check import first_reply_refused


def probe(script, count, timeout):
    return run_sampled([sys.executable, "-u", "-c", script], cwd=Path.cwd(), env=dict(os.environ),
                       timeout=timeout, progress_events=count)[0]


class WaveWatchdogTest(unittest.TestCase):
    def test_interactive_control_requires_the_observed_exception(self):
        self.assertFalse(first_reply_refused("native", '    raise TimeoutError("PING_REPLY_REQUIRED_BEFORE_EOF")'))
        native = "TimeoutError: PING_REPLY_REQUIRED_BEFORE_EOF (delivered=4096, replyBytes=0, afterDelivery=5000000000ns)"
        self.assertTrue(first_reply_refused("native", native))
        self.assertFalse(first_reply_refused("native", native.replace("5000000000", "4")))
        self.assertFalse(first_reply_refused("native", native.replace("4096", "0")))
        java = "Caused by: java.lang.AssertionError: PING_REPLY_REQUIRED_BEFORE_EOF after first 4096 bytes delivered"
        self.assertTrue(first_reply_refused("jvm", java))
        self.assertFalse(first_reply_refused("native-image", java.replace("AssertionError", "IllegalStateException")))

    def test_complete_waves_renew_the_watchdog(self):
        result = probe(
            "import time\nfor row in ['VERIFIED_WARMUP'] + ['SAMPLE {}'] * 5:\n"
            "    time.sleep(.30)\n    print(row)", 6, 1.2)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout.count("SAMPLE {}"), 5)

    def test_chatter_and_stderr_do_not_substitute_for_a_completed_wave(self):
        with self.assertRaisesRegex(TimeoutError, "0/1 waves"):
            probe("import sys,time\nwhile True:\n    print('working')\n"
                  "    print('SAMPLE {}',file=sys.stderr)\n    time.sleep(.05)", 1, .6)

    def test_final_cleanup_must_finish_after_the_last_wave(self):
        with self.assertRaisesRegex(TimeoutError, "1/1 waves"):
            probe("import time\nprint('SAMPLE {}')\ntime.sleep(10)", 1, .6)

    def test_incomplete_or_excess_success_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "0/1"):
            probe("print('no measured wave')", 1, 1)
        with self.assertRaisesRegex(ValueError, "More completed"):
            probe("print('SAMPLE {}\\nSAMPLE {}')", 1, 1)

    def test_preserve_an_actual_driver_failure(self):
        result = probe("import sys\nprint('actual error',file=sys.stderr)\nsys.exit(3)", 3, 1)
        self.assertEqual(3, result.returncode)
        self.assertIn("actual error", result.stderr)


if __name__ == "__main__":
    unittest.main()
