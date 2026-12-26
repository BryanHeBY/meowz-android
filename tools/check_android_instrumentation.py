"""Check AndroidJUnitRunner's raw per-method results, not adb's process exit."""

from pathlib import Path
import sys


def isolated(routes):
    # Android iproute2 prints the table as either a name or a number. The
    # device, not the table label, determines whether a default can transmit.
    rows = [line.split() for line in routes.splitlines() if line.strip()]
    return any(row[0] == "local" and "lo" in row for row in rows) and all(
        row[1:3] == ["dev", "dummy0"] and "via" not in row
        for row in rows if row[0] in {"default", "0.0.0.0/0", "::/0"}
    )


def check(expected_class, output):
    records = {}
    fields = {}
    total = None
    finished = False
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            fields[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.split(": ", 1)[1])
            method = fields.get("test")
            if finished or fields.get("class") != expected_class or not method:
                raise ValueError("Unexpected test in instrumentation report")
            count = int(fields.get("numtests", "0"))
            if count <= 0 or (total is not None and count != total):
                raise ValueError("Missing or inconsistent test count")
            total = count
            if code == 1 and method not in records:
                records[method] = "started"
            elif code == 0 and records.get(method) == "started":
                records[method] = "passed"
            else:
                raise ValueError(f"{expected_class}#{method}: non-passing or unexpected status {code}")
            fields.clear()
        elif line.startswith("INSTRUMENTATION_CODE: "):
            if finished or line != "INSTRUMENTATION_CODE: -1":
                raise ValueError("Runner did not finish successfully")
            finished = True
        elif line.startswith(("INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:")):
            raise ValueError(line)
    if not finished or fields or len(records) != total or set(records.values()) != {"passed"}:
        raise ValueError(f"{expected_class}: incomplete test run")
    return sorted(records)


if __name__ == "__main__":
    if sys.argv[1:] == ["--offline"]:
        sys.exit(0 if isolated(sys.stdin.read()) else 1)
    for method in check(sys.argv[1], Path(sys.argv[2]).read_text()):
        print(f"Verified device test: {sys.argv[1]}#{method}")
