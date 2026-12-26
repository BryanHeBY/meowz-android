"""Check the emulator's fixed-target CONNECT fixture using in-memory streams only."""
import io
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import Mock, patch
import importlib.util

spec = importlib.util.spec_from_file_location("http_proxy", Path(__file__).parents[1] / "http_proxy.py")
proxy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(proxy)


class HttpFixtureTest(TestCase):
    authority = "192.0.2.74:18080"

    def exchange(self, target=authority, path="/vpn-connect.txt", host=authority, body=b"payload"):
        request = (
            f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n"
            f"GET {path} HTTP/1.0\r\nHost: {host}\r\nConnection: close\r\n\r\n"
        ).encode()
        incoming = Mock()
        incoming.makefile.return_value = io.BytesIO(request)
        output, receipt = io.BytesIO(), io.StringIO()
        incoming.sendall.side_effect = output.write
        server = SimpleNamespace(authority=self.authority, origin_port=8080)
        with patch.object(proxy, "HTTPConnection") as origin, redirect_stdout(receipt), redirect_stderr(io.StringIO()):
            response = origin.return_value.getresponse.return_value
            response.status = 200
            response.read.return_value = body
            proxy.Probe(incoming, ("127.0.0.1", 10000), server)
        return origin, output.getvalue(), receipt.getvalue()

    def test_tunnel_only_fetches_the_loopback_fixture(self):
        origin, data, receipt = self.exchange()
        origin.assert_called_once_with("127.0.0.1", 8080, timeout=5)
        origin.return_value.request.assert_called_once_with("GET", "/vpn-connect.txt")
        self.assertTrue(data.startswith(b"HTTP/1.0 200 Connection Established\r\n\r\n"))
        self.assertTrue(data.endswith(b"\r\n\r\npayload"))
        self.assertEqual(receipt, f"CONNECT {self.authority} GET /vpn-connect.txt bytes=7\n")

    def test_wrong_target_host_or_path_cannot_open_the_origin(self):
        for args in ({"target": "wrong.test:443"}, {"host": "wrong.test"}, {"path": "/config.yaml"}):
            with self.subTest(args=args):
                origin, data, receipt = self.exchange(**args)
                origin.assert_not_called()
                self.assertIn(b"403 Forbidden", data)
                self.assertFalse(receipt)

    def test_empty_or_oversized_origin_body_cannot_earn_a_receipt(self):
        for payload in (b"", b"x" * 1025):
            with self.subTest(length=len(payload)):
                _, data, receipt = self.exchange(body=payload)
                self.assertIn(b"502 Bad Gateway", data)
                self.assertFalse(receipt)
