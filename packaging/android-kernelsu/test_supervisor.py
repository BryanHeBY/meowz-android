"""Host-only lifecycle tests using temporary directories and command doubles."""

import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest


MODULE = Path(__file__).resolve().parent


class SupervisorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.data = Path(tmp.name)
        self.logs = self.data / "logs"
        self.logs.mkdir()
        self.env = dict(os.environ, PATH=f"{self.data}:{os.environ['PATH']}",
                        DATA_DIR=tmp.name, SOCK_DIR=f"{tmp.name}/socket",
                        PACKAGES_LIST=f"{tmp.name}/packages.list",
                        DAEMON_BIN=f"{tmp.name}/daemon", CLI_BIN=f"{tmp.name}/cli")
        for command, body in {
            "chown": "exit 0",
            "getprop": "echo 1",
            "cli": 'echo "$*" >> "$DATA_DIR/calls"; exit 1',
            "daemon": 'echo "$1" >> "$DATA_DIR/launches"; exit 1',
            "sleep": 'case "$1" in 0.2) exit 0 ;; *) /bin/sleep "$1";; esac',
        }.items():
            path = self.data / command
            path.write_text(f"#!/bin/sh\n{body}\n")
            path.chmod(0o700)

    def run_module(self, script):
        return subprocess.run(["sh", MODULE / script], env=self.env, timeout=15,
                              capture_output=True, text=True)

    def test_failed_cleanup_leaves_state(self):
        record = self.data / "owned"
        record.write_text("important")
        result = self.run_module("uninstall.sh")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("incomplete", result.stderr)
        self.assertEqual(record.read_text(), "important")
        self.assertEqual((self.data / "launches").read_text(), "cli\n")

    def test_action_retries_cleanup_before_start_and_ignores_error_text(self):
        start = Path(f"/proc/{os.getpid()}/stat").read_text().split()[21]
        (self.logs / "supervisor.pid").write_text(f"{os.getpid()} {start}\n")
        (self.data / "cli").write_text(
            '#!/bin/sh\n'
            'case "$3" in status) cat "$DATA_DIR/status" ;; *) echo "$3" >> "$DATA_DIR/actions" ;; esac\n'
        )
        status = self.data / "status"
        status.write_text('daemon=1 engine=1 state=Stopped rev=0\ncleanup_pending=["tun"]\n')
        self.assertEqual(self.run_module("action.sh").returncode, 0)
        self.assertEqual((self.data / "actions").read_text(), "stop\n")
        status.write_text("daemon=1 engine=1 state=Stopped rev=0\nlast_error=state=Connected\n")
        self.assertEqual(self.run_module("action.sh").returncode, 0)
        self.assertEqual((self.data / "actions").read_text(), "stop\nstart\n")

    def test_delay_keeps_pid_and_blocks_offline_cleanup(self):
        child = subprocess.Popen(["sh", "-c", "trap '' TERM; echo ready; exec /bin/sleep 30"],
                                 stdout=subprocess.PIPE, text=True)
        try:
            self.assertEqual(child.stdout.readline(), "ready\n")
            pidfile = self.logs / "daemon.pid"
            start = Path(f"/proc/{child.pid}/stat").read_text().split()[21]
            pidfile.write_text(f"{child.pid} {start}\n")
            result = self.run_module("uninstall.sh")
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("cleanup pending", result.stderr)
            self.assertTrue(pidfile.exists())
            self.assertFalse((self.data / "launches").exists())
        finally:
            child.kill()
            child.wait()
            child.stdout.close()

    def test_backoff_and_repeated_action_do_not_start_second_supervisor(self):
        proc = subprocess.Popen(["sh", MODULE / "service.sh"], env=self.env)
        try:
            log = self.logs / "daemon.log"
            for _ in range(300):
                if log.exists() and "restarting in" in log.read_text():
                    break
                time.sleep(.01)
            else:
                self.fail("backoff not observed")
            self.assertNotEqual(self.run_module("service.sh").returncode, 0)
            for _ in range(2):
                self.assertNotEqual(self.run_module("action.sh").returncode, 0)
            self.assertEqual((self.data / "launches").read_text(), "serve\n")
            self.assertNotIn(" start", (self.data / "calls").read_text())
            self.assertEqual((self.logs / "supervisor.pid").read_text().split()[0], str(proc.pid))
        finally:
            proc.terminate()
            proc.wait(timeout=10)


if __name__ == "__main__":
    unittest.main()
