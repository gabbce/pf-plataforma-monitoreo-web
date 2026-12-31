"""Verify the single P1 reference session before and after central recreation."""

import json
import re

from test_compose import (
    BASE, CHASSIS, END, PRODUCER, compare_scenario, environment, run, snapshot,
    web_client, web_measurements,
)
from test_preparation import central_configuration, configuration, inventory
from test_work_sessions import PASSWORD, observing

SOURCES = {"engine.rpm": "rpm-b", "engine.coolant_temperature": "coolant-a"}
RECEIPTS = "SELECT record_id, status, storage_class FROM delivery_result ORDER BY attempt"


def reference(e, version):
    print("Generating one hour and checking the first delivery", flush=True)
    start = e.station("power-on", "--simulation.at=" + BASE)
    session = re.search(r"power=ON workSessionId=(\S+) sessionSequence=1 ", start)[1]
    output = e.station("simulate", "--simulation.base=" + BASE, "--simulation.duration=PT1H")
    assert "rpmReads=3600 coolantReads=1800 records=120" in output
    run_id = re.search(r"runId=(\S+)", output)[1]
    local = e.query("""
        SELECT record_id, sequence, occurred_at, applied_version, definition_id, value, unit, quality
        FROM operational_record WHERE run_id IS NOT NULL ORDER BY sequence
    """)
    batch = "--station.records.max-records=40"
    assert "confirmed=121 rejected=0 unanswered=0" in e.station("send-pending", batch, credential=e.token)
    first = snapshot(e.platform)
    compare_scenario(first[1:], local, version, session)
    for row in first[1:]:
        assert row["context"]["sourceId"] == SOURCES[row["original"]["definitionId"]]
    accepted = [(row["recordId"], "ACCEPTED", "OPERATIONAL") for row in first]
    assert e.query(RECEIPTS) == accepted

    print("Replaying only DATA while powered, then closing the session", flush=True)
    replay = e.station("resend-run", "--simulation.id=" + run_id, batch, credential=e.token)
    assert "confirmed=120 rejected=0 unanswered=0" in replay
    repeated = [(row[0], "ALREADY_STORED", "OPERATIONAL") for row in local]
    assert e.query(RECEIPTS) == accepted + repeated
    assert snapshot(e.platform) == first
    e.station("power-off", "--simulation.at=" + END, credential=e.token)
    stored = snapshot(e.platform)
    assert len(stored) == 122 and stored[:-1] == first
    assert e.query(RECEIPTS) == accepted + repeated + [(stored[-1]["recordId"], "ACCEPTED", "OPERATIONAL")]
    assert e.query("SELECT work_session_id, session_sequence, started_at, ended_at, state FROM work_session") == [
        (session, 1, BASE, END, "OFF")]
    identities = e.query("""
        SELECT record_id, work_session_id, session_sequence, delivery FROM operational_record ORDER BY sequence
    """)
    assert identities == [(row["recordId"], session, 1, "CONFIRMED") for row in stored]
    for row in stored:
        assert row["instanceId"] == CHASSIS and row["recordId"] == row["original"]["recordId"]
        assert row["storageClass"] == "OPERATIONAL" and row["receivedAt"] and row["visibleAtMicros"]
    for index, event, at in [(0, "started", BASE), (121, "ended", END)]:
        assert stored[index]["original"] == {
            "schemaVersion": 2, "instanceId": CHASSIS, "producerId": PRODUCER,
            "recordId": identities[index][0], "sequence": index + 1, "kind": "EVENT",
            "definitionId": "station.session." + event, "occurredAt": at, "timeValidity": "VALID",
            "workSessionId": session, "sessionSequence": 1, "payload": {},
        }
    return session, stored


def consult(e, session, data, previous=None):
    print("Checking authenticated API and browser against the original measurements", flush=True)
    folder = e.folder / ("after" if previous else "before")
    folder.mkdir()
    get = web_client(folder, e.accounts[PASSWORD])
    latest = get("work-sessions/latest")
    assert latest["session"] == {"workSessionId": session, "status": "FINISHED", "startedAt": BASE,
                                 "endedAt": END, "durationSeconds": 3600}
    for result in ([previous, latest] if previous else [latest]):
        cut = result["asOf"]
        assert get("work-sessions/latest", asOf=cut) == result
        assert get("work-sessions", asOf=cut) == {
            "asOf": cut, "items": [result["session"]], "page": 1, "size": 20, "total": 1}
        assert get(f"work-sessions/{session}", asOf=cut) == result
        web_measurements(get, data, session, cut)
    fixture = folder / "reference.json"
    fixture.write_text(json.dumps({"sessionId": session, "records": data, "singleSession": True}))
    with observing(e, "work-sessions-compose.ts", fixture):
        pass
    return latest


def central_resources(platform):
    # Include the two completed database provisioning jobs, not just running services.
    ids = run(*platform, "ps", "--all", "--quiet").splitlines()
    services = run(*platform, "config", "--services").splitlines()
    template = '{{index .Config.Labels "com.docker.compose.service"}} {{.Id}} {{json .Mounts}}'
    containers, volumes = {}, {}
    for line in run("docker", "inspect", "--format", template, *ids).splitlines():
        service, identifier, mounts = line.split(" ", 2)
        containers[service] = identifier
        # The provisioners inherit anonymous volumes from the database images.
        for mount in json.loads(mounts):
            if service in ("postgres", "mongodb") and mount["Type"] == "volume":
                volumes[service, mount["Destination"]] = mount["Name"]
    assert len(ids) == len(containers) and set(containers) == set(services)
    project = platform[platform.index("-p") + 1]
    assert volumes == {
        ("postgres", "/var/lib/postgresql"): project + "_postgres_data",
        ("mongodb", "/data/db"): project + "_mongo_data",
        ("mongodb", "/data/configdb"): project + "_mongo_config",
    }
    return containers, volumes


def verify(e):
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    _, applied = configuration(e)
    session, stored = reference(e, applied[2])
    latest = consult(e, session, stored[1:-1])
    entities = inventory(e)
    before, volumes = central_resources(e.platform)
    print("Recreating all central services on the same volumes", flush=True)
    run(*e.platform, "up", "-d", "--wait", "--no-build", "--force-recreate", timeout=300)
    after, mounted = central_resources(e.platform)
    assert volumes == mounted and before.keys() == after.keys()
    assert set(before.values()).isdisjoint(after.values())
    assert inventory(e) == entities and central_configuration(e) == applied
    assert snapshot(e.platform) == stored
    consult(e, session, stored[1:-1], latest)
    print("Checking browser restart with and without persistent access and after logout", flush=True)
    with observing(e, "access-restart-compose.ts", e.folder):
        pass


if __name__ == "__main__":
    with environment(sessions=True) as isolated:
        verify(isolated)
    print("P1 reference run and central persistence passed")
