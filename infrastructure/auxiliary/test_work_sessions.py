"""Verify the session workflow across Station, the platform and a real browser."""

import json
import os
import re
import subprocess
import time
from contextlib import contextmanager

from test_compose import (
    CHASSIS, NEXT_START, PORT, PRODUCER, ROOT, check_sessions, check_web_sessions,
    compare_scenario, environment, instant, run, snapshot, web_client,
)

PASSWORD = "PFC_DEMO_TECHNICIAN_PASSWORD"


@contextmanager
def observing(e, script, argument):
    process = subprocess.Popen(
        ["node", ROOT / "frontend/browser" / script, f"http://127.0.0.1:{PORT}", argument],
        cwd=ROOT, env={**os.environ, PASSWORD: e.accounts[PASSWORD]},
    )
    try:
        yield process
        assert process.wait(timeout=180) == 0, script
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=15)


def reference(e, start_sync, get):
    print("Checking the first hour against the scenario, SQLite and MongoDB", flush=True)
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    version, = e.query("SELECT applied_version FROM configuration_result WHERE result='APPLIED' AND confirmed=1")[0]
    run(*e.management, "management", "assign-session-producer", CHASSIS, PRODUCER)
    start_sync()
    run_id, stored = check_sessions(e.platform, e.station, e.token, [], version, 0)
    session = stored[0]["original"]["workSessionId"]
    data = stored[1:-1]
    run(*e.auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
    local = e.query("SELECT record_id,sequence,occurred_at,applied_version,definition_id,value,unit,quality "
                    "FROM operational_record WHERE run_id IS NOT NULL ORDER BY sequence")
    compare_scenario(data, local, version, session)
    first_cut = get("work-sessions/latest")

    print("Checking persistence, empty cycle and frozen queries", flush=True)
    run(*e.platform, "up", "-d", "--wait", "--no-deps", "--no-build", "--force-recreate", "records",
        env=dict(os.environ, PFC_RECORDS_FRESHNESS_RPM="PT15S", PFC_RECORDS_FRESHNESS_COOLANT="PT20S"))
    second = e.station("power-on", "--simulation.at=" + NEXT_START)
    second_id = re.search(r"power=ON workSessionId=(\S+) sessionSequence=2 ", second)[1]
    assert "confirmed=1" in e.station("send-pending", credential=e.token)
    assert "confirmed=120" in e.station("resend-run", "--simulation.id=" + run_id, credential=e.token)
    assert snapshot(e.platform)[:-1] == stored

    history = check_web_sessions(get, data, first_cut, second_id)
    fixture = e.folder / "reference.json"
    fixture.write_text(json.dumps({"sessionId": session, "records": data}))
    print("Checking the historical chart, pages, panels and query latency", flush=True)
    with observing(e, "work-sessions-compose.ts", fixture):
        pass
    return second_id, history


@contextmanager
def offline(e):
    # Only the sender loses its link. The independent acquisition process and web API stay up.
    sender = run(*e.auxiliary, "ps", "-q", "auxiliary")
    project = e.auxiliary[e.auxiliary.index("-p") + 1]
    assert re.fullmatch(r"pfc-auxiliary-[0-9a-f]{12}", project)
    network = project + "_default"
    run("docker", "network", "disconnect", network, sender)
    try:
        yield sender
    finally:
        run("docker", "network", "connect", network, sender)


def continuous_progress(e):
    # simulation-status reads scenario_run.next_position from SQLite in a transaction.
    # Copying the database file while the acquisition process writes is unsafe.
    status = e.station("simulation-status")
    match = re.search(r"runId=(\S+) state=RUNNING mode=CONTINUOUS .* records=(\d+)", status)
    assert match, "Continuous acquisition stopped while offline"
    return match[1], int(match[2])


def additions(previous, current):
    # The sender can deliver recent readings before older pending ones.
    # A later snapshot sorted by sequence may fill gaps anywhere in the list.
    remaining = {row["recordId"]: row for row in current}
    assert len(remaining) == len(current)
    for row in previous:
        assert remaining.pop(row["recordId"], None) == row, row["recordId"]
    return remaining.values()


def live(e, start_sync, get, second, history):
    print("Checking continuous acquisition and automatic delivery with the machine open", flush=True)
    e.postgres("""INSERT INTO management.parameter_assignment
                  (type_id, parameter_key, instance_id, interval_seconds, valid_from)
                  VALUES ('embolsadora','engine.rpm.recordInterval','000123',4,now()),
                         ('embolsadora','engine.coolant_temperature.recordInterval','000123',4,now())""")
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    e.station("power-cut")
    start_sync()
    with observing(e, "live-sessions-compose.ts", e.folder) as process:
        def wait_for(event):
            deadline = time.monotonic() + 120
            while not (e.folder / event).exists():
                if process.poll() is not None or time.monotonic() >= deadline:
                    raise AssertionError("Browser did not observe " + event)
                time.sleep(0.2)
            print("Browser observed " + event, flush=True)

        wait_for("ready")
        power = e.station("power-on")
        third = re.search(r"power=ON workSessionId=(\S+) sessionSequence=3 ", power)[1]
        worker = run(*e.auxiliary, "run", "-d", "--no-deps", "auxiliary", "simulate", "--simulation.mode=continuous")
        wait_for("fresh")
        with offline(e):
            before = snapshot(e.platform)
            lost = instant(get("work-sessions/latest")["asOf"])
            run_id, initial_count = continuous_progress(e)
            wait_for("stale")
            assert run("docker", "inspect", "--format", "{{.State.Health.Status}}", worker) == "healthy"
            same_run, current_count = continuous_progress(e)
            assert same_run == run_id and current_count > initial_count
            assert snapshot(e.platform) == before
            print(f"Offline acquisition added {current_count - initial_count} undelivered records", flush=True)
            frozen = get("work-sessions/latest")
            current = frozen["session"]
            assert current["workSessionId"] == third and current["status"] == "IN_PROGRESS"
        wait_for("recovered")
        # A fresh pair can arrive ahead of the backlog. Wait for the pre-reconnect
        # readings of both variables before checking their identity and timestamps.
        deadline = time.monotonic() + 90
        cutoff = instant(frozen["asOf"])
        while True:
            resumed = snapshot(e.platform)
            delivered = additions(before, resumed)
            delayed = {row["original"]["definitionId"] for row in delivered
                       if lost < instant(row["original"]["occurredAt"]) < cutoff < instant(row["receivedAt"])}
            if delayed == {"engine.rpm", "engine.coolant_temperature"}:
                break
            assert time.monotonic() < deadline, delayed
            time.sleep(1)
        print("Both variables acquired offline and delivered on reconnection", flush=True)
        with offline(e) as sender:
            output = run("docker", "exec", sender, "java", "-jar", "/app/app.jar", "power-off")
            assert "Session end pending" in output or "Shutdown deadline expired without delivery" in output
            assert run("docker", "wait", worker, timeout=45) == "0"
            assert get("work-sessions/latest")["session"]["status"] == "IN_PROGRESS"
        # An OFF Station cannot flush its pending end until the next power-on.
        power = e.station("power-on")
        fourth = re.search(r"power=ON workSessionId=(\S+) sessionSequence=4 ", power)[1]
        wait_for("finished")
        # The browser can see the empty cycle before its first separate activity pulse.
        deadline = time.monotonic() + 30
        while True:
            sessions = get("work-sessions")["items"]
            assert len(sessions) == 4 and all(item["status"] == "FINISHED" for item in sessions[1:])
            assert sessions[0]["workSessionId"] == fourth, "Unexpected latest cycle"
            status = sessions[0]["status"]
            if status == "IN_PROGRESS":
                break
            assert status == "END_UNCONFIRMED", status
            assert time.monotonic() < deadline, "No fresh activity for the fourth cycle"
            time.sleep(0.5)
        assert sessions[1]["workSessionId"] == third
        assert sessions[2]["workSessionId"] == second and sessions[2]["endedAt"] == NEXT_START
        assert history("engine.rpm", 1)["total"] == 60
        e.postgres("""DELETE FROM management.web_role_permission
                      WHERE role_id='TECHNICAL_SERVICE' AND permission_id='MACHINE_READ'""")
        assert history("engine.rpm", 2, status=403)["code"] == "ACCESS_DENIED"

    run(*e.auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
    local = e.query("SELECT record_id,occurred_at,delivery FROM operational_record ORDER BY sequence")
    final = snapshot(e.platform)
    additions(resumed, final)
    assert len(local) == len({row[0] for row in local})
    assert local == [(row["original"]["recordId"], row["original"]["occurredAt"], "CONFIRMED") for row in final]
    first = final[0]["original"]["workSessionId"]
    events = [row["original"]["workSessionId"] for row in final if row["original"]["kind"] == "EVENT"]
    assert events == [first, first, second, third, third, fourth]
    assert final[-2]["original"]["definitionId"] == "station.session.ended"
    assert final[-1]["original"]["workSessionId"] == fourth
    print("All records confirmed exactly once in storage", flush=True)


def verify(e):
    cycles = e.folder / "cycles.json"
    cycles.write_text(json.dumps({"services": {"auxiliary": {"environment": {
        "STATION_SESSIONS_ENABLED": "true", "STATION_SESSIONS_ACTIVITY_INTERVAL": "2s",
        "STATION_SESSIONS_SHUTDOWN_TIMEOUT": "30s"}}}}))
    e.auxiliary.extend(["-f", str(cycles)])
    sync = [*e.auxiliary, "-f", str(ROOT / "infrastructure/auxiliary/compose.sync.yaml")]
    settings = dict(os.environ, STATION_SECRET_PATH=str(e.token), STATION_RECORDS_INTERVAL="1s",
                    STATION_RECORDS_ATTEMPTS="1", STATION_RECORDS_MAX_RETRY_DELAY="4s")

    def start_sync():
        run(*sync, "up", "-d", "--force-recreate", "--wait", "--no-build", env=settings)

    get = web_client(e.folder, e.accounts[PASSWORD])
    second, history = reference(e, start_sync, get)
    live(e, start_sync, get, second, history)


if __name__ == "__main__":
    with environment() as isolated:
        verify(isolated)
