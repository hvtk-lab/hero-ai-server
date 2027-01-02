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

EXPECTED_PROTOCOL_VERSION = 3


def wait_until_ready(server, client, root, version, expected_protocol=EXPECTED_PROTOCOL_VERSION):
    expected = dict(
        application="hero-ai-server",
        version=version,
        protocolVersion=expected_protocol,
        status="ready",
    )
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if server.poll() is not None:
            sys.exit(f"Server exited during startup (code {server.returncode})")
        try:
            response = client.open(root + "/ready", timeout=2)
        except HTTPError as error:
            sys.exit(f"Readiness check failed: {error}")
        except OSError:
            time.sleep(0.5)
            continue
        with response:
            body = json.load(response)
            if response.status != 200 or body != expected:
                sys.exit(f"Unexpected readiness response: {response.status} {body}, expected {expected}")
            print(f"GET /ready returned {response.status} {body}")
            return
    sys.exit("Server did not become ready within 30 seconds")


def build_sync_request(hero_id="a", expected_protocol=EXPECTED_PROTOCOL_VERSION):
    return dict(
        schemaVersion=expected_protocol,
        sessionEpoch=1,
        campaign=dict(playerId=hero_id, scenarioId="test", playerName="Test", birthYear=155),
        currentDate=dict(year=190, month=3, day=15),
        playerHero=dict(heroId=hero_id, name="Test", factionId="wei"),
    )


def verify_hero_journal(journal, expected_hero_id):
    if not isinstance(journal, dict):
        sys.exit(f"Unexpected hero journal payload: {journal!r}")
    lookup = journal.get("lookup")
    if not isinstance(lookup, dict):
        sys.exit(f"Hero journal missing lookup payload: {journal!r}")
    if lookup.get("selectedHeroId") != expected_hero_id or lookup.get("viewerHeroId") != expected_hero_id:
        sys.exit(
            f"Hero journal lookup ids mismatch: selectedHeroId={lookup.get('selectedHeroId')!r}, "
            f"viewerHeroId={lookup.get('viewerHeroId')!r}, expected={expected_hero_id!r}"
        )
    if not isinstance(lookup.get("rows"), list):
        sys.exit(f"Hero journal lookup.rows is not a list: {lookup.get('rows')!r}")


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
            client = build_opener(ProxyHandler({}))
            root = f"http://127.0.0.1:{port}"
            version = launcher.parents[1].name.removeprefix("hero-ai-server-")
            wait_until_ready(server, client, root, version)
            base = root + "/api/v1"
            hero_id = "a"
            request = build_sync_request(hero_id=hero_id)
            sync = Request(base + "/session/sync", json.dumps(request).encode(),
                           {"Content-Type": "application/json"})
            with client.open(sync, timeout=10) as response:
                session = json.load(response)
            query = f"campaignKey={session['campaignKey']}&sessionEpoch={session['sessionEpoch']}"
            with client.open(base + "/social/journal?" + query, timeout=10) as response:
                json.load(response)
            with client.open(base + "/social/journal?" + query + f"&heroId={hero_id}", timeout=10) as response:
                hero_journal = json.load(response)
            verify_hero_journal(hero_journal, hero_id)
            if session["serverVersion"] != version:
                sys.exit("Session version differs from the distribution")

            # Ingest one protocol v3 DayTick with 3-slot bonds + unclassifiedRomance, verify Lookup, and replay batch.
            partner_id = "b"
            day_tick_batch = dict(
                schemaVersion=EXPECTED_PROTOCOL_VERSION,
                campaignKey=session["campaignKey"],
                sessionEpoch=session["sessionEpoch"],
                batchSequence=1,
                events=[
                    dict(
                        type="day_tick",
                        date=dict(year=190, month=3, day=15),
                        heroes=[
                            dict(
                                heroId=hero_id,
                                name="Test",
                                factionId="wei",
                                nativeSocial=dict(
                                    bonds=dict(
                                        sworn=[partner_id],
                                        romance={},
                                        spouse=[],
                                        unclassifiedRomance=["c"],
                                    )
                                ),
                            ),
                            dict(
                                heroId=partner_id,
                                name="Partner",
                                factionId="wei",
                                nativeSocial=dict(
                                    bonds=dict(
                                        sworn=[hero_id],
                                        romance={},
                                        spouse=[],
                                    )
                                ),
                            ),
                        ],
                    )
                ],
            )
            batch_req = Request(
                base + "/events/batch",
                json.dumps(day_tick_batch).encode(),
                {"Content-Type": "application/json"},
            )
            with client.open(batch_req, timeout=10) as response:
                ack1 = json.load(response)
            if ack1.get("processedEvents") != 1:
                sys.exit(f"Unexpected DayTick ack: {ack1!r}")
            with client.open(base + "/social/journal?" + query + f"&heroId={hero_id}", timeout=10) as response:
                after_tick = json.load(response)
            verify_hero_journal(after_tick, hero_id)
            rows = after_tick["lookup"]["rows"]
            if not any((row.get("partner") or {}).get("heroId") == partner_id for row in rows):
                sys.exit(f"Expected partner '{partner_id}' in lookup rows after DayTick v3: {rows!r}")
            # Replay same batch sequence — must succeed idempotently without duplicating bonds.
            with client.open(batch_req, timeout=10) as response:
                ack2 = json.load(response)
            if ack2.get("accepted") is False:
                sys.exit(f"Unexpected replay response: {ack2!r}")

            # R1.1: Re-send sync same campaign WITHOUT sessionEpoch on earlier day 190-03-14 -> must 409 session_required.
            rogue_sync = dict(
                schemaVersion=EXPECTED_PROTOCOL_VERSION,
                campaign=request["campaign"],
                currentDate=dict(year=190, month=3, day=14),
                playerHero=request["playerHero"],
            )
            rogue_req = Request(
                base + "/session/sync",
                json.dumps(rogue_sync).encode(),
                {"Content-Type": "application/json"},
            )
            try:
                with client.open(rogue_req, timeout=10) as response:
                    sys.exit(f"Expected 409 for legacy sync without epoch, got {response.status}: {response.read().decode()}")
            except HTTPError as err:
                body = json.loads(err.read().decode())
                if err.code != 409 or body.get("error") != "session_required" or body.get("currentEpoch") != 1:
                    sys.exit(f"Unexpected conflict response for legacy sync: {err.code} {body!r}")
                print(f"POST /api/v1/session/sync (missing epoch) returned {err.code} {body}")

            # Replay seq 1 after rejected legacy sync -> must 202 and preserve partner B in Lookup.
            with client.open(batch_req, timeout=10) as response:
                if response.status != 202:
                    sys.exit(f"Expected 202 on replay after rejected sync, got {response.status}")
                ack3 = json.load(response)
            if ack3 != ack1:
                sys.exit(f"Replay receipt changed after rejected sync: {ack3!r} vs {ack1!r}")
            with client.open(base + "/social/journal?" + query + f"&heroId={hero_id}", timeout=10) as response:
                after_replay = json.load(response)
            verify_hero_journal(after_replay, hero_id)
            replay_rows = after_replay["lookup"]["rows"]
            if not any((row.get("partner") or {}).get("heroId") == partner_id for row in replay_rows):
                sys.exit(f"Partner '{partner_id}' lost from lookup after rejected legacy sync + replay: {replay_rows!r}")

            # Valid sequence 2 must process cleanly without needing a new session.
            day16_batch = dict(
                day_tick_batch,
                batchSequence=2,
                events=[dict(day_tick_batch["events"][0], date=dict(year=190, month=3, day=16))],
            )
            batch2_req = Request(
                base + "/events/batch",
                json.dumps(day16_batch).encode(),
                {"Content-Type": "application/json"},
            )
            with client.open(batch2_req, timeout=10) as response:
                if response.status != 202:
                    sys.exit(f"Expected 202 on sequence 2, got {response.status}")
                ack_seq2 = json.load(response)
            if ack_seq2.get("processedEvents") != 1:
                sys.exit(f"Unexpected sequence 2 ack: {ack_seq2!r}")

            print("Session sync, DayTick v3 ingest, R1 legacy-sync 409 guard, Lookup, replay, seq 2, and journal passed")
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
