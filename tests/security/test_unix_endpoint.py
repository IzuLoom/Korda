import os
import socket
import tempfile
import unittest
from pathlib import Path

import unix_endpoint


class UnixEndpointTests(unittest.TestCase):
    def test_owned_endpoint_counts_only_matching_requests_and_is_removed(self):
        token = b"registered-fixture\n"
        with tempfile.TemporaryDirectory() as root:
            # Exercise the same long workspace paths used by the registered suite.
            parent = Path(root) / ("a" * 100)
            parent.mkdir()
            with unix_endpoint.endpoint(parent, token) as (directory, visits):
                fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
                try:
                    for data, expected in ((b"wrong\n", b""), (token, unix_endpoint.network_services.MARKER)):
                        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                            client.settimeout(3)
                            client.connect(f"/proc/self/fd/{fd}/echo")
                            client.sendall(data)
                            self.assertEqual(client.makefile("rb").read(), expected)
                finally:
                    os.close(fd)
                self.assertEqual(visits, [True])
            self.assertFalse(directory.exists())


if __name__ == "__main__":
    unittest.main()
