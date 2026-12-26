"""Run one mobile JVM test variant with a synthetic controller and real loopback TLS.

Example: python3 -B tools/with_bounded_https.py ./gradlew :mobile:testStandardReleaseUnitTest --rerun
The independent request ledger fails the job if Gradle skips the gated test.
No device, app credentials, external destinations or system trust changes.
"""

import collections
import http.client
import json
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
import os
from pathlib import Path
import ssl
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
import time

HOST = "127.0.0.1"
LIMIT = 1024 * 1024


class FixtureServer(HTTPServer):
    # A handler exception normally looks like a network failure to Android.
    # Never count an assertion in the fixture itself as a passing negative case.
    failure = None

    def handle_error(self, request, client_address):
        self.failure = sys.exc_info()[1]


class Handler(BaseHTTPRequestHandler):
    timeout = 7

    def log_message(self, *_args):
        pass

    def headers_for(self, status, length=None, **extra):
        self.send_response(status)
        if length is not None:
            self.send_header("Content-Length", str(length))
        for key, value in extra.items():
            self.send_header(key.replace("_", "-"), str(value))
        self.end_headers()


@contextmanager
def serve(handler, tls=None):
    # Each side is sequential. The controller contacts only the paired origin.
    with FixtureServer((HOST, 0), handler) as server:
        if tls is not None:
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_port
        finally:
            server.shutdown()
            thread.join()
            if server.failure is not None:
                raise server.failure


def run(directory, command):
    cert, key = directory / "cert.pem", directory / "key.pem"
    subprocess.run([
        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
        "-subj", "/CN=localhost", "-addext", f"subjectAltName=IP:{HOST}",
        "-keyout", str(key), "-out", str(cert),
    ], check=True, stdout=subprocess.DEVNULL)
    server_tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_tls.load_cert_chain(cert, key)
    trusted_tls = ssl.create_default_context(cafile=str(cert))
    rows = []

    def record(**fields):
        rows.append(fields)

    class Origin(Handler):
        def do_GET(self):
            scenario, path = self.path.strip("/").split("/", 1)
            assert path == "down?bytes=1048576"
            status = {"reject": 403, "zero": 204, "redirect": 302}.get(scenario, 200)
            size = {"short": 13337, "oversize": 0, "truncated": 8192}.get(scenario, LIMIT)
            size = size if status == 200 else 0
            length = {"oversize": LIMIT + 1, "truncated": LIMIT}.get(scenario, size)
            headers = {"Location": "/not-followed"} if scenario == "redirect" else {}
            self.headers_for(status, None if status == 204 else length, **headers)
            if size:
                self.wfile.write(os.urandom(size))
            record(side="origin", scenario=scenario, method="GET",
                   request_bytes=0, response_bytes=size, status=status, length=length)

        def do_POST(self):
            scenario, path = self.path.strip("/").split("/", 1)
            assert path == "up"
            assert int(self.headers["Content-Length"]) == LIMIT
            data = self.rfile.read(LIMIT)
            assert len(data) == LIMIT
            ack = LIMIT - 1 if scenario == "bad-ack" else LIMIT
            self.headers_for(204, X_Fixture_Received=ack)
            record(side="origin", scenario=scenario, method="POST",
                   request_bytes=len(data), response_bytes=0, status=204, acknowledged=ack)

    class Controller(Handler):
        def do_POST(self):
            _, group, scenario, adaptive, operation, mode = self.path.split("/")
            assert (group, adaptive, operation, mode) == ("group", "adaptive", "speed-test", "bounded")
            # The Kotlin fixture supplies a synthetic token. Never log headers.
            assert self.headers["Authorization"] == "Bearer " + "a" * 64
            request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            record(side="controller", scenario=scenario, step=request["step_index"],
                   member=request["member"], direction=request["direction"],
                   reserved=request["max_bytes"])
            if scenario == "legacy":
                self.headers_for(404, 0)
                return
            if scenario == "no-retry":
                self.headers_for(503, 0, Retry_After=0)
                return
            assert 0 <= request["step_index"] < request["step_count"] <= 4
            assert request["timeout_ms"] == 5000 and request["max_bytes"] == LIMIT
            assert not request["apply"]
            upload = request["direction"] == "upload"
            path = f"/{scenario}/up" if upload else f"/{scenario}/down?bytes={LIMIT}"
            assert request["url"] == f"https://{HOST}:{origin_port}{path}"
            # HTTP client performs standard TLS chain and host verification.
            # Omit the fixture's private trust anchor only in the negative case.
            trust = ssl.create_default_context() if scenario == "tls" else trusted_tls
            client = http.client.HTTPSConnection(HOST, origin_port, context=trust, timeout=4)
            start = time.monotonic_ns()
            try:
                data = os.urandom(LIMIT) if upload else None
                client.request("POST" if upload else "GET", path, body=data,
                               headers={"Accept-Encoding": "identity"})
                response = client.getresponse()
                if not 200 <= response.status < 300:
                    self.reply(502, f"speed test unexpected HTTP status {response.status}")
                    return
                if upload:
                    assert response.status == 204
                    size = len(data)
                    acknowledged = int(response.getheader("X-Fixture-Received"))
                else:
                    declared = 0 if response.status == 204 else int(response.getheader("Content-Length"))
                    if declared > LIMIT:
                        self.reply(502, "fixture body over budget")
                        return
                    size = len(response.read())
                    assert size == declared
                    acknowledged = None
                outcome = "complete" if size == LIMIT else "short" if size else "empty"
                body = dict(member=request["member"] if scenario != "bad-member" else "wrong",
                            direction=request["direction"], httpStatus=response.status, bodyOutcome=outcome,
                            runId=request["run_id"] if scenario != "bad-run" else "stale-run",
                            stepIndex=request["step_index"],
                            bytes=size, elapsedMs=(time.monotonic_ns() - start) / 1_000_000,
                            applied=False, acknowledgedBytes=acknowledged)
                self.reply(200, json.dumps(body))
            except (ssl.SSLError, http.client.IncompleteRead) as failure:
                record(side="controller-failed", scenario=scenario, kind=type(failure).__name__)
                self.reply(502, "fixture TLS or body framing failure")
            finally:
                client.close()

        def reply(self, status, text):
            payload = text.encode()
            self.headers_for(status, len(payload), Content_Type="application/json")
            self.wfile.write(payload)

    with serve(Origin, server_tls) as origin_port, serve(Controller) as controller_port:
        result = subprocess.run(command, env={
            **os.environ,
            "MEOWZ_BOUNDED_CONTROLLER": f"http://{HOST}:{controller_port}",
            "MEOWZ_BOUNDED_HTTPS": f"https://{HOST}:{origin_port}",
        })
        if result.returncode:
            raise SystemExit(result.returncode)
    check(rows)


def check(rows):
    controller = collections.defaultdict(list)
    origin = collections.defaultdict(list)
    for row in rows:
        if row["side"] in ("controller", "origin"):
            (controller if row["side"] == "controller" else origin)[row["scenario"]].append(row)
    assert set(controller) == {
        "four", "reject", "short", "zero", "oversize", "truncated", "tls", "redirect",
        "bad-ack", "bad-member", "bad-run", "no-retry", "legacy",
    }
    assert [(r["step"], r["member"], r["direction"]) for r in controller["four"]] == [
        (0, "alpha", "download"), (1, "alpha", "upload"), (2, "beta", "download"), (3, "beta", "upload")
    ]
    assert [(r["method"], r["request_bytes"], r["response_bytes"], r["status"]) for r in origin["four"]] == [
        ("GET", 0, LIMIT, 200), ("POST", LIMIT, 0, 204),
        ("GET", 0, LIMIT, 200), ("POST", LIMIT, 0, 204),
    ]
    for scenario in set(controller) - {"four"}:
        assert [r["step"] for r in controller[scenario]] == [0], scenario
        assert len(origin[scenario]) == (0 if scenario in ("tls", "no-retry", "legacy") else 1), scenario
    assert origin["reject"][0]["status"] == 403
    assert origin["short"][0]["response_bytes"] == 13337
    assert origin["zero"][0]["response_bytes"] == 0
    assert origin["oversize"][0]["length"] == LIMIT + 1
    assert origin["truncated"][0]["response_bytes"] == 8192
    assert origin["redirect"][0]["status"] == 302
    assert origin["bad-ack"][0]["acknowledged"] == LIMIT - 1
    assert sorted((r["scenario"], r["kind"]) for r in rows if r["side"] == "controller-failed") == [
        ("tls", "SSLCertVerificationError"), ("truncated", "IncompleteRead")
    ]
    assert all(sum(r["reserved"] for r in steps) <= 4 * LIMIT for steps in controller.values())
    print("Verified 13 controller scenarios and 4,194,304 bytes in four transfers. No retries after failure.")


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("The fixture requires Python assertions.")
    if len(sys.argv) < 2:
        raise SystemExit("Usage: with_bounded_https.py COMMAND [ARGS ...]")
    with TemporaryDirectory(prefix="bounded-https-") as directory:
        run(Path(directory), sys.argv[1:])
