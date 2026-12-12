"""Run the extracted distribution against an isolated database on loopback."""

import json
import os
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener


def check_health(server, port):
    client = build_opener(ProxyHandler({}))
    url = f"http://127.0.0.1:{port}/health"
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if server.poll() is not None:
            sys.exit(f"Server exited during startup (code {server.returncode})")
        try:
            response = client.open(url, timeout=2)
        except HTTPError as error:
            sys.exit(f"Health check failed: {error}")
        except OSError:
            time.sleep(0.5)
            continue
        with response:
            body = json.load(response)
            if response.status != 200 or body.get("status") != "ok":
                sys.exit(f"Unexpected health response: {response.status} {body}")
            print(f"GET /health returned {response.status} {body}")
            return
    sys.exit("Server did not become healthy within 30 seconds")


def main():
    launcher = Path(sys.argv[1]).resolve(strict=True)
    env = None
    if os.name == "nt":
        runtime = launcher.parents[1] / "runtime"
        (runtime / "legal/java.base/LICENSE").resolve(strict=True)
        (runtime / "bin/java.exe").resolve(strict=True)
        env = dict(os.environ, JAVA_HOME="missing", PATH=os.environ["SystemRoot"] + r"\System32")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]

    with tempfile.TemporaryDirectory() as work:
        command = [launcher, "--port", str(port), "--db", str(Path(work) / "smoke.db")]
        server = subprocess.Popen(command + ["--stop-on-stdin-close"], cwd=work, env=env, stdin=subprocess.PIPE)
        try:
            check_health(server, port)
            client = build_opener(ProxyHandler({}))
            root = f"http://127.0.0.1:{port}"
            version = launcher.parents[1].name.removeprefix("hero-ai-server-")
            with client.open(root + "/ready", timeout=2) as response:
                identity = json.load(response)
            expected = dict(application="hero-ai-server", version=version, protocolVersion=1, status="ready")
            if identity != expected:
                sys.exit(f"Unexpected identity: {identity}, expected {expected}")
            print(f"GET /ready returned {identity}")
            base = root + "/api/v1"
            request = dict(schemaVersion=1, sessionEpoch=1,
                           campaign=dict(playerId="a", scenarioId="test", playerName="Test", birthYear=155),
                           currentDate=dict(year=190, month=3, day=15),
                           playerHero=dict(heroId="a", name="Test", factionId="wei"))
            sync = Request(base + "/session/sync", json.dumps(request).encode(),
                           {"Content-Type": "application/json"})
            with client.open(sync, timeout=10) as response:
                session = json.load(response)
            query = f"campaignKey={session['campaignKey']}&sessionEpoch={session['sessionEpoch']}"
            with client.open(base + "/social/journal?" + query, timeout=10) as response:
                json.load(response)
            if session["serverVersion"] != version:
                sys.exit("Session version differs from the distribution")
            print("Session sync and journal passed")
            server.stdin.close()
            if server.wait(timeout=15) != 0:
                sys.exit("Server failed to exit cleanly on stdin EOF")
            print("Host pipe closed, server exited cleanly")
        finally:
            if server.poll() is None:
                if os.name != "nt":
                    server.terminate()
                else:
                    subprocess.run(["taskkill", "/PID", str(server.pid), "/T", "/F"], check=True)
            try:
                server.wait(timeout=5)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()


if __name__ == "__main__":
    main()
