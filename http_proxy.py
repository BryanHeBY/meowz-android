#!/usr/bin/env python3
"""One bounded HTTP CONNECT contract for the emulator. Never dials a client-supplied target."""
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
import sys


class Probe(BaseHTTPRequestHandler):
    timeout = 8

    def do_CONNECT(self):
        # The Android VPN targets a documentation address. Only the host
        # proxy knows the actual local origin. Direct access cannot pass.
        if self.path != self.server.authority or self.headers.get("Host") != self.server.authority:
            self.send_error(403)
            return
        self.send_response_only(200, "Connection Established")
        self.end_headers()
        self.wfile.flush()
        self.raw_requestline = self.rfile.readline(1024)
        if not self.parse_request():
            return
        self.close_connection = True
        if (self.command, self.path, self.headers.get("Host")) != (
            "GET", "/vpn-connect.txt", self.server.authority
        ):
            self.send_error(403)
            return

        # Rebuild the single permitted GET. No target, path, credentials or
        # other client headers are copied to the upstream HTTP server.
        origin = HTTPConnection("127.0.0.1", self.server.origin_port, timeout=5)
        try:
            origin.request("GET", "/vpn-connect.txt")
            response = origin.getresponse()
            payload = response.read(1025)
            if response.status != 200 or not 0 < len(payload) <= 1024:
                self.send_error(502)
                return
        finally:
            origin.close()

        self.send_response_only(200, "OK")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)
        print(f"CONNECT {self.server.authority} GET {self.path} bytes={len(payload)}", flush=True)


if __name__ == "__main__":
    with HTTPServer(("127.0.0.1", int(sys.argv[1])), Probe) as server:
        server.origin_port = int(sys.argv[2])
        server.authority = sys.argv[3]
        print(f"READY {server.server_port}", flush=True)
        server.serve_forever()
