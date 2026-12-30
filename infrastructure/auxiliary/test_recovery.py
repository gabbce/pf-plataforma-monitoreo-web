"""Recover an offline queue across a software restart and a source change."""

import os
import time
from decimal import Decimal

from test_compose import CHASSIS, PRODUCER, ROOT, environment, instant, post, run, snapshot, web_client
from test_work_sessions import PASSWORD, additions, offline

START = "2026-01-16T02:59:00Z"
MIDNIGHT = "2026-01-16T03:00:00Z"
END = "2026-01-16T03:01:00Z"
RPM = "engine.rpm"
COOLANT = "engine.coolant_temperature"
DATA = """
    SELECT record_id, sequence, occurred_at, definition_id, value, unit, quality, applied_version,
           work_session_id, session_sequence, delivery
    FROM operational_record WHERE run_id IS NOT NULL ORDER BY sequence
"""


def collect_offline(e):
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    e.station("power-on", "--simulation.at=" + START)
    assert "confirmed=1" in e.station("send-pending", credential=e.token)
    get = web_client(e.folder, e.accounts[PASSWORD])
    session = get("work-sessions/latest")["session"]["workSessionId"]
    with offline(e) as auxiliary:
        # Run acquisition in the disconnected container. Read SQLite only between
        # bounded runs, with no background sender or acquisition writer.
        assert not e.query(DATA)
        for count, at in enumerate((START, MIDNIGHT), 1):
            output = run("docker", "exec", auxiliary, "java", "-jar", "/app/app.jar",
                         "simulate", "--simulation.base=" + at, "--simulation.duration=PT1S")
            assert "records=2" in output
            rows = e.query(DATA)
            assert len(rows) == 2 * count and all(row[-1] == "PENDING" for row in rows)
            cut = get("work-sessions/latest")
            assert cut["session"]["workSessionId"] == session
            assert not get(f"work-sessions/{session}/measurements/latest", asOf=cut["asOf"])["items"]
    assert not e.query("SELECT 1 FROM simulation WHERE state='RUNNING'")
    assert [(row[2], row[3]) for row in rows] == [(at, key) for at in (START, MIDNIGHT) for key in (RPM, COOLANT)]
    assert all(row[8:10] == (session, 1) for row in rows)
    return session, rows, get


def change_context(e):
    e.postgres("""
        INSERT INTO management.data_source (instance_id, source_id, origin, reference)
            VALUES ('000123', 'rpm-c', 'SENSOR', 'rpm-c');
        UPDATE management.data_source_binding SET valid_until='2026-01-16T03:00:00Z'
            WHERE instance_id='000123' AND definition_id='engine.rpm' AND source_id='rpm-b';
        INSERT INTO management.data_source_binding
            (instance_id, type_id, definition_id, source_id, valid_from)
            VALUES ('000123', 'embolsadora', 'engine.rpm', 'rpm-c', '2026-01-16T03:00:00Z');
        INSERT INTO management.parameter_assignment
            (type_id, parameter_key, instance_id, interval_seconds, valid_from)
            VALUES ('embolsadora', 'engine.rpm.recordInterval', '000123', 30, now());
    """)
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    [(version,)] = e.query("SELECT applied_version FROM configuration_state")
    return version


def restart_sender(e):
    sync = [*e.auxiliary, "-f", str(ROOT / "infrastructure/auxiliary/compose.sync.yaml")]
    settings = dict(os.environ, STATION_SECRET_PATH=str(e.token), STATION_RECORDS_INTERVAL="1s")
    previous = run(*e.auxiliary, "ps", "-q", "auxiliary")
    run(*sync, "up", "-d", "--wait", "--force-recreate", "--no-build", env=settings)
    assert run(*e.auxiliary, "ps", "-q", "auxiliary") != previous
    deadline = time.monotonic() + 90
    while "Summary[confirmed=4" not in run(*sync, "logs", "auxiliary", env=settings):
        assert time.monotonic() < deadline, "Pending records were not confirmed after restart"
        time.sleep(1)
    # Stop the writer before inspecting the SQLite copy. Keep the same power cycle.
    run(*e.auxiliary, "up", "-d", "--wait", "--force-recreate", "--no-build")


def verify(e):
    print("Checking the local queue and web access across midnight", flush=True)
    session, rows, get = collect_offline(e)
    version = change_context(e)
    assert all(row[7] != version for row in rows)
    path = f"work-sessions/{session}/measurements"

    # Deliver the newer RPM sample first through the real endpoint. The test
    # adapter deliberately withholds its acknowledgement from Station.
    record_id, sequence, at, key, value, unit, quality, applied, *_ = rows[2]
    record = dict(schemaVersion=2, recordId=record_id, sequence=sequence, instanceId=CHASSIS,
                  producerId=PRODUCER, workSessionId=session, sessionSequence=1, kind="DATA",
                  definitionId=key, subsystemId="engine", occurredAt=at, timeValidity="VALID",
                  appliedConfigVersion=applied, payload=dict(value=int(Decimal(value)), unit=unit, quality=quality))
    [receipt] = post("records", e.token, {"records": [record]}, 200)["results"]
    assert receipt["status"] == "ACCEPTED" and receipt["recordId"] == record_id
    before = snapshot(e.platform)
    assert len(before) == 2 and e.query(DATA) == rows
    frozen = get("work-sessions/latest")["asOf"]
    single = get(path + "/history", asOf=frozen, definitionId=RPM)
    assert [item["recordId"] for item in single["items"]] == [record_id]

    print("Restarting with four pending DATA and no running simulation", flush=True)
    restart_sender(e)
    assert e.query(DATA) == [(*row[:-1], "CONFIRMED") for row in rows]
    assert e.query("SELECT work_session_id, state FROM work_session") == [(session, "ON")]
    receipts = e.query("""SELECT record_id, status FROM delivery_result JOIN operational_record USING(record_id)
                          WHERE run_id IS NOT NULL ORDER BY sequence""")
    assert receipts == [(row[0], "ALREADY_STORED" if row[0] == record_id else "ACCEPTED") for row in rows]
    restored = snapshot(e.platform)
    assert len(restored) == 5 and len(additions(before, restored)) == 3
    for row, stored in zip(rows, restored[1:], strict=True):
        original = stored["original"]
        assert (original["recordId"], original["sequence"], original["occurredAt"], original["definitionId"]) == row[:4]
        assert Decimal(original["payload"]["value"]) == Decimal(row[4])
        assert (original["payload"]["unit"], original["payload"]["quality"], original["appliedConfigVersion"]) == row[5:8]
        assert original["workSessionId"] == session and instant(stored["receivedAt"]) > instant(MIDNIGHT)

    conflict = dict(record, payload=dict(record["payload"], value=record["payload"]["value"] + 1))
    [result] = post("records", e.token, {"records": [conflict]}, 200)["results"]
    assert result["status"] == "REJECTED" and result["reason"] == "RECORD_ID_CONFLICT"
    assert snapshot(e.platform) == restored
    e.station("power-off", "--simulation.at=" + END, credential=e.token)
    latest = get("work-sessions/latest")
    assert latest["session"] == dict(workSessionId=session, status="FINISHED", startedAt=START,
                                     endedAt=END, durationSeconds=120)
    cut = latest["asOf"]
    assert get(path + "/history", asOf=frozen, definitionId=RPM) == single
    readings = get(path + "/latest", asOf=cut)["items"]
    assert {item["measurement"]["recordId"] for item in readings} == {row[0] for row in rows[2:]}
    for key, sources in [(RPM, ["rpm-b", "rpm-c"]), (COOLANT, ["coolant-a", "coolant-a"])]:
        history = get(path + "/history", asOf=cut, definitionId=key)
        expected = [entry for entry in restored[1:] if entry["original"]["definitionId"] == key]
        for item, stored, source in zip(history["items"], expected, sources, strict=True):
            assert item["context"]["sourceId"] == stored["context"]["sourceId"] == source
            assert item["context"]["appliedConfigVersion"] == applied
            assert item["receivedAt"] == stored["receivedAt"] and item["recordId"] == stored["recordId"]


if __name__ == "__main__":
    with environment(sessions=True) as isolated:
        verify(isolated)
    print("Offline recovery and historical context passed")
