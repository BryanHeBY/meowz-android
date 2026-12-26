import unittest

from check_android_instrumentation import check, isolated


def status(code, method="connect", total=1):
    return (
        "INSTRUMENTATION_STATUS: class=ExampleTest\n"
        f"INSTRUMENTATION_STATUS: numtests={total}\n"
        f"INSTRUMENTATION_STATUS: test={method}\n"
        f"INSTRUMENTATION_STATUS_CODE: {code}\n"
    )


DONE = "INSTRUMENTATION_CODE: -1\n"


class InstrumentationResultsTest(unittest.TestCase):
    def test_android_named_and_numbered_discard_tables_are_not_uplinks(self):
        loopback = "local 127.0.0.1 dev lo table local proto kernel scope host\n"
        routes = loopback + (
            "default dev dummy0 table 1002 proto static scope link\n"
            "default dev dummy0 table 1002 proto static metric 1024 pref medium\n"
        )
        self.assertTrue(isolated(routes))
        self.assertTrue(isolated(routes.replace("1002", "dummy0")))
        self.assertFalse(isolated(""))
        self.assertFalse(isolated("ip: permission denied"))
        for entry in ("default via 10.0.2.2 dev wlan0", "default dev eth0 table 1002",
                      "default dev tun0 table dummy0", "::/0 via fe80::1 dev wlan0",
                      "0.0.0.0/0 dev eth0", "default via 10.0.2.2 dev dummy0"):
            with self.subTest(entry=entry):
                self.assertFalse(isolated(routes + entry))

    def test_each_started_method_must_finish_once(self):
        two = "".join(status(c, m, 2) for m in ("connect", "stop") for c in (1, 0))
        self.assertEqual(["connect", "stop"], check("ExampleTest", two + DONE))

    def test_rejects_errors_failures_skips_and_assumptions_even_if_runner_succeeds(self):
        for code in (-1, -2, -3, -4):
            with self.subTest(code=code), self.assertRaises(ValueError):
                check("ExampleTest", status(1) + status(code) + DONE)

    def test_rejects_absent_unrelated_duplicate_and_incomplete_results(self):
        ok = status(1) + status(0)
        for report in (DONE, ok, ok + ok + DONE, status(1) + DONE, status(0) + DONE,
                       ok.replace("ExampleTest", "OtherTest") + DONE,
                       ok.replace("numtests=1", "numtests=2") + DONE):
            with self.subTest(report=report), self.assertRaises(ValueError):
                check("ExampleTest", report)
