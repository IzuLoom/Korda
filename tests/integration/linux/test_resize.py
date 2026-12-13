"""Require the complete initial PTY size line before the resize and its input echo."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "parity"))
from upstream import initial_size_line


class ResizeHandshakeTest(unittest.TestCase):
    def test_each_partial_read_waits_and_keeps_the_original_terminal_bytes(self):
        for complete in (b"24 80\n", b"24 80\r\n", b"24 80\r\r\n"):
            output = bytearray()
            for byte in complete:
                self.assertFalse(initial_size_line(output))
                output.append(byte)
            self.assertTrue(initial_size_line(output))
            self.assertEqual(output, complete)

    def test_wrong_dimensions_and_truncated_lines_fail(self):
        for wrong in (b"80 24\r\n", b"24 80go\r\n", b"24 80\rX", b"24 80\r\r\r\n"):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(AssertionError, "incorrect initial"):
                initial_size_line(wrong)
        for partial in (b"", b"24", b"24 80", b"24 80\r", b"24 80\r\r"):
            with self.subTest(partial=partial), self.assertRaisesRegex(AssertionError, "truncated initial"):
                initial_size_line(partial, eof=True)
