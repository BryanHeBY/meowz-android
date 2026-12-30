"""Host-only lifecycle tests using temporary directories and command doubles."""

import os
from pathlib import Path
import socket
import shutil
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
        # Exercise the actual native ZIP layout, not the source directory
        # which also contains scripts exclusive to the thin DU variant.
        self.module = self.data / "native_module"
        self.module.mkdir()
        for name in ("action.sh", "common.sh", "service.sh", "uninstall.sh"):
            shutil.copyfile(MODULE / name, self.module / name)
        (self.module / "module.prop").write_text("id=meowz-ksu\nversionCode=1000122\n")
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
        return subprocess.run(["sh", self.module / script], env=self.env, timeout=15,
                              capture_output=True, text=True)

    def test_supervisor_lock_is_held_by_parent_and_released_on_exit(self):
        # Check the same open file description survives the flock command.
        holder = subprocess.Popen(
            ["sh", "-c", '. "$0"; lock_supervisor || exit 1; echo locked; read stop',
             self.module / "common.sh"], env=self.env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
        )
        try:
            self.assertEqual(holder.stdout.readline().strip(), "locked")
            contender = subprocess.run(
                ["sh", "-c", '. "$0"; lock_supervisor', self.module / "common.sh"],
                env=self.env, timeout=3)
            self.assertNotEqual(contender.returncode, 0)
        finally:
            if holder.stdin:
                holder.stdin.close()
            holder.wait(timeout=3)
            if holder.stdout:
                holder.stdout.close()
        free = subprocess.run(
            ["sh", "-c", '. "$0"; lock_supervisor', self.module / "common.sh"],
            env=self.env, timeout=3)
        self.assertEqual(free.returncode, 0)

    def test_stale_start_time_cannot_keep_readiness_wait_alive(self):
        start = Path(f"/proc/{os.getpid()}/stat").read_text().split()[21]
        (self.logs / "daemon.pid").write_text(f"{os.getpid()} {start}\n")
        result = subprocess.run(
            ["sh", "-c", '. "$0"; wait_and_label_socket "$1" "$2"', self.module / "common.sh",
             str(os.getpid()), str(int(start) + 1)],
            env=self.env, timeout=3, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 1)
        self.assertFalse((self.data / "calls").exists())

    def placeholder_socket(self, name):
        place = self.data / "socket" / name
        place.parent.mkdir(exist_ok=True)
        with socket.socket(socket.AF_UNIX) as placeholder:
            placeholder.bind(str(place))  # Type check only. Never listen.
        return place

    def test_late_socket_is_labeled_only_after_current_child_answers(self):
        self.placeholder_socket("delayed")
        self.placeholder_socket("replacement")
        sock = self.data / "socket" / "meowz.sock"
        (self.data / "packages.list").write_text("io.github.bryanheby.meowz.ksu 10123\n")
        (self.data / "daemon").write_text(
            '#!/bin/sh\necho "$1" >> "$DATA_DIR/launches"\nexec /bin/sleep 30\n'
        )
        # Materialize the socket only after 50 initial attempts. The CLI then
        # simulates a failed exit, wrong PID, rejected ping, swap, and hang.
        (self.data / "sleep").write_text(r"""#!/bin/sh
case "$1" in
    0.1) echo fast >> "$DATA_DIR/fast" ;;
    1) if [ -S "$SOCK_DIR/delayed" ]; then mv "$SOCK_DIR/delayed" "$SOCK_DIR/meowz.sock"; fi
       echo slow >> "$DATA_DIR/delays"
       exec /bin/sleep 0.01 ;;
    *) exec /bin/sleep "$1" ;;
esac
""")
        (self.data / "cli").write_text(r"""#!/bin/sh
read -r pid start < "$DATA_DIR/logs/daemon.pid" || exit 1
ok=true
result=0
case $(wc -l < "$DATA_DIR/delays") in
    1) result=1 ;;
    2) pid=1 ;;
    3) ok=false ;;
    4) mv "$SOCK_DIR/replacement" "$SOCK_DIR/meowz.sock" ;;
    5) exec /bin/sleep 30 ;;
esac
printf '{"ok":%s,"pid":%s}\n' "$ok" "$pid"
exit "$result"
""")
        for name in ("chown", "chmod", "chcon"):
            stub = self.data / name
            stub.write_text(f'#!/bin/sh\necho "{name} $*" >> "$DATA_DIR/labels"\n')
            stub.chmod(0o700)
        proc = subprocess.Popen(["sh", self.module / "service.sh"], env=self.env)
        try:
            labels = self.data / "labels"
            for _ in range(1000):
                if labels.exists() and f"chcon u:object_r:meowz_sock_file:s0 {sock}\n" in labels.read_text():
                    break
                time.sleep(.01)
            else:
                self.fail("late socket was never labeled")
            self.assertEqual((self.data / "fast").read_text().splitlines(), ["fast"] * 50)
            self.assertEqual((self.data / "delays").read_text().splitlines(), ["slow"] * 6)
            self.assertEqual((self.data / "launches").read_text(), "serve\n")
            self.assertEqual(labels.read_text().count(f"chown 0:10123 {sock}\n"), 1)
            self.assertIn(f"chmod 0660 {sock}\n", labels.read_text())
            log = (self.logs / "daemon.log").read_text()
            for stage in ("socket_pending", "ping_command", "ping_reply", "socket_changed"):
                self.assertEqual(log.count(f"stage={stage}"), 1, log)
        finally:
            proc.terminate()
            proc.wait(timeout=10)

    def test_socket_access_failure_rechecks_ping_and_retries_without_spamming(self):
        sock = self.placeholder_socket("meowz.sock")
        start = Path(f"/proc/{os.getpid()}/stat").read_text().split()[21]
        (self.logs / "daemon.pid").write_text(f"{os.getpid()} {start}\n")
        (self.data / "cli").write_text(
            '#!/bin/sh\necho ping >> "$DATA_DIR/calls"\n'
            f"""echo '{{"ok":true,"pid":{os.getpid()}}}'\n"""
        )
        (self.data / "sleep").write_text('#!/bin/sh\necho "$1" >> "$DATA_DIR/delays"\n')
        # Fail each directory and socket permission command twice. Each
        # failure requires another live ping, but only one diagnostic.
        for name in ("chown", "chmod", "chcon"):
            stub = self.data / name
            stub.write_text(r"""#!/bin/sh
target=socket
if [ "$2" = "$SOCK_DIR" ]; then target=directory; fi
log="$DATA_DIR/${target}_${0##*/}"
echo "$*" >> "$log"
[ "$(wc -l < "$log")" -ge 3 ]
""")
            stub.chmod(0o700)
        result = subprocess.run(
            ["sh", "-c", '. "$0"; wait_and_label_socket "$1" "$2"', self.module / "common.sh",
             str(os.getpid()), start],
            env=self.env, timeout=10, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.data / "calls").read_text().splitlines(), ["ping"] * 13)
        self.assertEqual((self.data / "delays").read_text().splitlines(), ["1"] * 12)
        for target in ("socket", "directory"):
            for op in ("chown", "chmod", "chcon"):
                self.assertEqual(result.stderr.count(f"stage={target}_{op}"), 1)
        self.assertIn(f"0:0 {sock}\n", (self.data / "socket_chown").read_text())
        self.assertIn(f"0600 {sock}\n", (self.data / "socket_chmod").read_text())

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
        proc = subprocess.Popen(["sh", self.module / "service.sh"], env=self.env)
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
