#!/usr/bin/env python3
"""The launcher on a machine whose default Java is not a JDK 25 (CI job "launcher on another JDK").

    check-launcher-jdk.py <application folder>

Run with JDK 17 as the `java` on the PATH and a JDK 25 installed somewhere the launcher looks. It starts
`java eolent/Eolent.java mcp` in the application as an MCP client does, checks that an `initialize` request gets its
answer, that the command line runs as one child process of the launcher (on the JDK 25 it found), and that the child is
gone after the launcher is killed hard (SIGKILL; TerminateProcess on Windows), which runs no shutdown hook.
"""

import json
import os
import subprocess
import sys
import threading
import time

WINDOWS = os.name == "nt"


def children(pid):
    if WINDOWS:
        out = subprocess.run(
            ["powershell", "-NoProfile", "-Command",
             f"(Get-CimInstance Win32_Process -Filter 'ParentProcessId={pid}').ProcessId"],
            capture_output=True, text=True, check=True).stdout
    else:
        out = subprocess.run(["pgrep", "-P", str(pid)], capture_output=True, text=True).stdout
    return [int(line) for line in out.split()]


def command_line(pid):
    if WINDOWS:
        return subprocess.run(
            ["powershell", "-NoProfile", "-Command",
             f"(Get-CimInstance Win32_Process -Filter 'ProcessId={pid}').CommandLine"],
            capture_output=True, text=True).stdout.strip()
    return subprocess.run(["ps", "-o", "command=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()


def alive(pid):
    if WINDOWS:
        out = subprocess.run(["tasklist", "/FI", f"PID eq {pid}", "/NH"], capture_output=True, text=True).stdout
        return str(pid) in out
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def main():
    app = sys.argv[1]
    launcher = subprocess.Popen(
        ["java", os.path.join("eolent", "Eolent.java"), "mcp"],
        cwd=app, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=sys.stderr)
    request = {
        "jsonrpc": "2.0", "id": 1, "method": "initialize",
        "params": {"protocolVersion": "2025-06-18", "capabilities": {},
                   "clientInfo": {"name": "eolent-ci", "version": "1"}},
    }
    launcher.stdin.write((json.dumps(request) + "\n").encode())
    launcher.stdin.flush()

    answer = []
    reader = threading.Thread(target=lambda: answer.append(launcher.stdout.readline()), daemon=True)
    reader.start()
    reader.join(180)
    if not answer or not answer[0]:
        launcher.kill()
        sys.exit("no answer to initialize within 180 seconds")
    response = json.loads(answer[0])
    if response.get("id") != 1 or "serverInfo" not in response.get("result", {}):
        launcher.kill()
        sys.exit(f"unexpected answer to initialize: {answer[0]!r}")
    print("initialize answered by", response["result"]["serverInfo"])

    found = children(launcher.pid)
    if len(found) != 1:
        launcher.kill()
        sys.exit(f"expected the command line as the launcher's one child process, found {found}")
    child = found[0]
    print("the command line runs as", command_line(child))

    launcher.kill()
    launcher.wait()
    for _ in range(60):
        if not alive(child):
            print("the command line ended with the launcher")
            return
        time.sleep(0.5)
    sys.exit(f"the command line (process {child}) still runs 30 seconds after the launcher was killed")


if __name__ == "__main__":
    main()
