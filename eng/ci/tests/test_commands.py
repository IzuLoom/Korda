from pathlib import Path
import shlex
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
from eng.build.commands import maven_options


class MavenOptionsTest(unittest.TestCase):
    def test_windows_native_paths_and_both_quote_styles(self):
        environment = {"MXC_MAVEN_ARGS": r'''-Dmaven.repo.local=C:\cache --settings "C:\My Settings\user.xml" '-Dlabel=one two' '''}
        with patch("eng.build.commands.os.name", "nt"):
            self.assertEqual(maven_options(environment), [r"-Dmaven.repo.local=C:\cache", "--settings",
                                                         r"C:\My Settings\user.xml", "-Dlabel=one two"])

    def test_windows_round_trips_arguments_encoded_by_shlex_join(self):
        arguments = ["-Dmaven.repo.local=C:\\Maven Cache\\", "-Dlabel=build's metadata", "-Dempty="]
        with patch("eng.build.commands.os.name", "nt"):
            self.assertEqual(maven_options({"MXC_MAVEN_ARGS": shlex.join(arguments)}), arguments)

    def test_posix_preserves_shell_style_escapes(self):
        with patch("eng.build.commands.os.name", "posix"):
            self.assertEqual(maven_options({"MXC_MAVEN_ARGS": r"-Dlabel=one\ two"}), ["-Dlabel=one two"])
