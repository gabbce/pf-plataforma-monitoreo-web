"""Exercise the two independent P1 Compose projects with disposable fixtures."""

import ipaddress
import json
import os
import re
import secrets
import sqlite3
import subprocess
import tempfile
import time
from contextlib import ExitStack, closing, contextmanager
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import Decimal, ROUND_HALF_UP
from http.client import HTTPConnection
from pathlib import Path
from typing import Callable
from urllib.parse import urlencode
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[2]
BASE = "2026-01-15T12:00:00Z"
END = "2026-01-15T13:00:00Z"
NEXT_START = "2026-01-15T13:01:00Z"
PORT = int(os.environ.get("PFC_TEST_PORT", "8095"))
CHASSIS = "000123"
PRODUCER = "station-01"
DATABASE = "/var/lib/station/station.sqlite"
PERMISSIONS = ["CONFIGURATION_READ", "CONFIGURATION_RESULTS_WRITE", "RECORDS_WRITE"]


def instant(timestamp):
    # Docker and Java may emit nanoseconds. Python 3.10 accepts up to six digits.
    return datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", timestamp).replace("Z", "+00:00"))


def run(*args, data=None, env=None, failure=False, timeout=150):
    result = subprocess.run(args, cwd=ROOT, input=data, capture_output=True, text=True,
                            timeout=timeout, env=env)
    output = result.stdout + result.stderr
    if (result.returncode != 0) != failure:
        diagnostics = [line for line in output.splitlines() if "Exception" in line or "ERROR" in line]
        raise RuntimeError(f"{args[0]} {args[-1]} returned {result.returncode}: "
                           + "\n".join(diagnostics[:4] or output.splitlines()[-5:]))
    return result.stdout.strip() if not failure else output


def secret(folder, name):
    path = folder / name
    path.write_text(secrets.token_hex(32))
    path.chmod(0o444)
    return path


def project(stack, folder, name, suffix, subnets, *, sessions=False):
    manifest = ROOT / "infrastructure" / name / "compose.yaml"
    command = ["docker", "compose", "-p", f"pfc-{name}-{suffix}", "-f", str(manifest)]
    override = folder / f"{name}.json"
    if name == "platform":
        names = ["postgres_password", "management_db_password", "mongo_password",
                 "records_mongo_password", "records_to_management_token"]
        config = {"secrets": {key: {"file": str(secret(folder, key))} for key in names}}
    else:
        config = {"services": {"auxiliary": {"environment": {
            "STATION_INSTANCE_ID": CHASSIS, "STATION_PRODUCER_ID": PRODUCER,
            "STATION_SESSIONS_ENABLED": "true" if sessions else "false",
            "STATION_PLATFORM_URL": f"http://host.docker.internal:{PORT}",
            "STATION_REQUEST_TIMEOUT": "45s"}}}}
    networks = ["default", "ingress", "management-db", "records-db"] if name == "platform" else ["default"]
    config["networks"] = {key: {"ipam": {"config": [{"subnet": str(next(subnets))}]}} for key in networks}
    override.write_text(json.dumps(config))
    command += ["-f", str(override)]
    if name == "platform" and PORT != 8095:
        ports = folder / "ports.yaml"
        ports.write_text(f'services:\n  nginx:\n    ports: !override ["127.0.0.1:{PORT}:80"]\n')
        command += ["-f", str(ports)]
    run(*command, "config", "--quiet")
    stack.callback(run, *command, "down", "--volumes", "--remove-orphans", "--rmi", "local")
    run(*command, "build", timeout=1200)
    return command


def mongo(platform, expression):
    script = """
        const db = new Mongo("mongodb://localhost").getDB("records");
        db.getSiblingDB("admin").auth("root", require("fs").readFileSync("/run/secrets/mongo_password","utf8"));
    """
    script += "print(EJSON.stringify(" + expression + ", {relaxed:true}));"
    return json.loads(run(*platform, "exec", "-T", "mongodb", "mongosh", "--nodb", "--quiet", "--eval", script))


def snapshot(platform):
    return mongo(platform, """db.operational_records.find({},
        {_id:0, instanceId:1, recordId:1, original:1, context:1, receivedAt:1, visibleAtMicros:1, storageClass:1})
        .sort({"original.sequence":1}).toArray()""")


def post(path, credential, body, expected):
    with closing(HTTPConnection("localhost", PORT, timeout=20)) as connection:
        connection.request("POST", "/integration/v1/" + path, json.dumps(body), {
            "Content-Type": "application/json", "Authorization": "Bearer " + credential.read_text()})
        response = connection.getresponse()
        assert response.status == expected, (path, response.status, expected)
        data = response.read()
        return json.loads(data) if data else None


def pulse(session, ordinal, sequence, producer=PRODUCER):
    return {"instanceId": CHASSIS, "producerId": producer, "workSessionId": session,
            "sessionSequence": ordinal, "activitySequence": sequence,
            "sentAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")}


def check_sessions(platform, station, token, originals, version, legacy_count):
    start = station("power-on", "--simulation.at=" + BASE)
    session = re.search(r"power=ON workSessionId=(\S+) sessionSequence=1 ", start)[1]
    output = station("simulate", "--simulation.base=" + BASE, "--simulation.duration=PT1H")
    run_id = re.search(r"runId=(\S+)", output)[1]
    assert "rpmReads=3600 coolantReads=1800 records=120" in output
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        state = mongo(platform, """({
            count:db.operational_records.countDocuments({}),
            pulses:db.work_session_activity.find().sort({activitySequence:1}).toArray()
        })""")
        if state["count"] == legacy_count + 121 and len(state["pulses"]) >= 2:
            break
        time.sleep(1)
    else:
        raise AssertionError("Automatic session delivery or periodic activity missing")
    previous = 0
    for evidence in state["pulses"]:
        assert evidence["instanceId"] == CHASSIS and evidence["producerId"] == PRODUCER
        assert evidence["workSessionId"] == session and evidence["sessionSequence"] == 1
        assert evidence["activitySequence"] > previous
        assert evidence["sentAt"] and evidence["receivedAt"] and evidence["visibleAtMicros"] and evidence["expiresAt"]
        previous = evidence["activitySequence"]
    station("power-off", "--simulation.at=" + END, credential=token)
    stored = snapshot(platform)
    assert stored[:len(originals)] == originals
    assert all(row["original"]["schemaVersion"] == 1 and "workSessionId" not in row["original"]
               for row in stored[:legacy_count])
    cycle = stored[legacy_count:]
    expected = [("EVENT", "station.session.started")]
    expected += [("DATA", "engine.rpm"), ("DATA", "engine.coolant_temperature")] * 60
    expected.append(("EVENT", "station.session.ended"))
    for row, (kind, definition) in zip(cycle, expected, strict=True):
        record = row["original"]
        assert row["storageClass"] == "OPERATIONAL" and row["receivedAt"] and row["visibleAtMicros"]
        assert record["schemaVersion"] == 2 and record["workSessionId"] == session and record["sessionSequence"] == 1
        assert record["kind"] == kind and record["definitionId"] == definition
        if kind == "DATA":
            assert record["appliedConfigVersion"] == version
        else:
            assert record["payload"] == {} and "appliedConfigVersion" not in record
    post("work-sessions/activity", token, pulse(session, 1, previous + 100), 409)
    assert snapshot(platform) == stored
    return run_id, stored


def check_legacy_producer(platform, other, stored):
    # The second credential has ordinary record access, but no session assignment.
    start = next(row["original"] for row in stored if row["original"]["definitionId"] == "station.session.started")
    foreign = dict(start, producerId="other-station", recordId=str(uuid4()),
                   workSessionId=str(uuid4()), sequence=2)
    post("records", other, {"records": [foreign]}, 403)
    post("work-sessions/activity", other, pulse(foreign["workSessionId"], 1, 1, "other-station"), 403)
    legacy = dict(stored[0]["original"], producerId="other-station", recordId=str(uuid4()))
    legacy["payload"] = dict(legacy["payload"], value=int(Decimal(legacy["payload"]["value"])))
    accepted, denied = post("records", other, {"records": [legacy, foreign]}, 200)["results"]
    assert accepted["recordId"] == legacy["recordId"] and accepted["status"] == "ACCEPTED"
    assert denied["recordId"] == foreign["recordId"] and denied["status"] == "REJECTED"
    assert denied["reason"] == "IDENTITY_OUT_OF_SCOPE"
    ids = mongo(platform, 'db.operational_records.distinct("recordId", {"original.producerId":"other-station"})')
    assert ids == [legacy["recordId"]]


def web_client(folder, password):
    cookies = str(folder / "cookies")
    curl = ["curl", "-sS", "--max-time", "20", "--noproxy", "*", "-b", cookies, "-c", cookies]
    api = f"http://localhost:{PORT}/api/v1"
    csrf = json.loads(run(*curl, "-f", api + "/auth/csrf"))["token"]
    run(*curl, "-f", "-H", "Content-Type: application/json", "-H", "X-CSRF-TOKEN: " + csrf,
        "--data-binary", "@-", api + "/auth/session",
        data=json.dumps({"identifier": "tecnico-ejemplo", "password": password}))

    def get(path, status=200, chassis=CHASSIS, **params):
        url = api + f"/machines/{chassis}/" + path
        if params:
            url += "?" + urlencode(params)
        headers = folder / "headers"
        body, code = run(*curl, "-D", str(headers), "-w", "\\n%{http_code}", url).rsplit("\n", 1)
        assert int(code) == status, (path, status, code)
        assert re.search(r"^cache-control:.*\bno-store\b", headers.read_text(), re.I | re.M), path
        return json.loads(body, parse_float=Decimal)

    return get


def web_measurements(get, originals, session=None, as_of=None):
    path = f"work-sessions/{session}/measurements" if session else "measurements"
    result = get(path + "/latest", **({"asOf": as_of} if session else {}))
    if session:
        assert result["asOf"] == as_of
    expected = {item["original"]["definitionId"]: item for item in originals}
    assert len(result["items"]) == 2
    for item in result["items"]:
        reading = item["measurement"]
        stored = expected.pop(reading["definitionId"])
        value = stored["original"]
        assert reading["recordId"] == value["recordId"]
        assert reading["value"] == Decimal(value["payload"]["value"])
        assert reading["unit"] == value["payload"]["unit"] and reading["quality"] == "VALID"
        assert reading["occurredAt"] == value["occurredAt"] and reading["receivedAt"] == stored["receivedAt"]
        assert reading["context"]["appliedConfigVersion"] == value["appliedConfigVersion"]
        assert reading["context"]["sourceId"] == stored["context"]["sourceId"]

    def history(definition, page, chassis=CHASSIS, status=200):
        interval = {} if session else {"from": BASE, "to": END}
        return get(path + "/history", status=status, chassis=chassis, definitionId=definition,
                   page=page, asOf=result["asOf"], **interval)

    for definition in ("engine.rpm", "engine.coolant_temperature"):
        expected = [entry for entry in originals if entry["original"]["definitionId"] == definition]
        for page in range(1, 4):
            response = history(definition, page)
            items = response.pop("items")
            assert response == {"asOf": result["asOf"], "page": page, "size": 20, "total": 60}
            for reading, entry in zip(items, expected[(page - 1) * 20:page * 20], strict=True):
                original = entry["original"]
                assert reading["definitionId"] == definition and reading["recordId"] == original["recordId"]
                assert reading["occurredAt"] == original["occurredAt"] and reading["receivedAt"] == entry["receivedAt"]
                assert reading["value"] == Decimal(original["payload"]["value"])
                assert reading["unit"] == original["payload"]["unit"] and reading["quality"] == "VALID"
                assert reading["context"]["appliedConfigVersion"] == original["appliedConfigVersion"]
                assert reading["context"]["sourceId"] == entry["context"]["sourceId"]

    outside = history("engine.rpm", 2**31)
    assert outside["page"] == 2**31 and outside["total"] == 60 and outside["items"] == []
    denied = history("engine.rpm", 1, chassis="123", status=403)
    assert denied["code"] == "ACCESS_DENIED" and set(denied) == {"type", "title", "status", "code"}
    assert history("engine.rpm", 1)["total"] == 60
    return history


def check_web_sessions(get, data, first_cut, second_id):
    first_id = data[0]["original"]["workSessionId"]
    first = {"workSessionId": first_id, "status": "FINISHED", "startedAt": BASE,
             "endedAt": END, "durationSeconds": 3600}
    second = {"workSessionId": second_id, "status": "IN_PROGRESS", "startedAt": NEXT_START,
              "endedAt": None, "durationSeconds": None}
    assert first_cut["session"] == first
    assert get("work-sessions/latest", asOf=first_cut["asOf"]) == first_cut
    assert get(f"work-sessions/{second_id}", asOf=first_cut["asOf"], status=404) == get(
        f"work-sessions/{uuid4()}", asOf=first_cut["asOf"], status=404)
    latest = get("work-sessions/latest")
    assert latest["session"] == second
    cut = latest["asOf"]
    assert get("work-sessions", asOf=cut) == {
        "asOf": cut, "page": 1, "size": 20, "total": 2, "items": [second, first]}
    assert get(f"work-sessions/{first_id}", asOf=cut) == {"asOf": cut, "session": first}
    empty = f"work-sessions/{second_id}/measurements"
    assert get(empty + "/latest", asOf=cut) == {"asOf": cut, "items": []}
    assert get(empty + "/history", definitionId="engine.rpm", asOf=cut) == {
        "asOf": cut, "page": 1, "size": 20, "total": 0, "items": []}
    history = web_measurements(get, data, first_id, cut)
    window = {"from": "2026-01-15T12:59:00Z", "to": END}
    page = get(f"work-sessions/{first_id}/measurements/history", definitionId="engine.rpm", asOf=cut, **window)
    assert page["asOf"] == cut and page["total"] == 1
    assert page["items"][0]["recordId"] == data[-2]["original"]["recordId"]
    assert get("work-sessions", asOf=cut, **window)["items"] == [first]
    return history


def check_revocation(postgres, legacy_history, history):
    # Both series keep their own original cut and the same web session across revocation.
    assert legacy_history("engine.rpm", 1)["total"] == 60
    assert history("engine.rpm", 1)["total"] == 60
    postgres("""DELETE FROM management.web_role_permission
                WHERE role_id = 'TECHNICAL_SERVICE' AND permission_id = 'MACHINE_READ'""")
    denied = legacy_history("engine.rpm", 2, status=403)
    assert denied["code"] == "ACCESS_DENIED" and history("engine.rpm", 2, status=403) == denied


def compare_scenario(originals, local, version, session=None):
    scenario = ROOT / "station/auxiliary/src/main/resources/engine-scenario.json"
    stages = json.loads(scenario.read_text())["stages"]
    assert len(originals) == len(local) == 120
    start = datetime.fromisoformat(BASE.replace("Z", "+00:00"))
    signals = [("rpm", "engine.rpm", "rpm", "1"), ("coolant", "engine.coolant_temperature", "°C", ".01")]
    for index, item in enumerate(originals):
        second = index // 2 * 60
        offset = second
        for stage in stages:
            if offset < stage["seconds"]:
                break
            offset -= stage["seconds"]
        key, definition, unit, scale = signals[index % 2]
        low, high = stage[key]
        value = Decimal(low) + Decimal(high - low) * offset / stage["seconds"]
        expected = value.quantize(Decimal(scale), rounding=ROUND_HALF_UP)
        occurrence = (start + timedelta(seconds=second)).strftime("%Y-%m-%dT%H:%M:%SZ")
        original = item["original"]
        assert item["storageClass"] == "OPERATIONAL" and item["receivedAt"]
        expected_record = {
            "schemaVersion": 1, "recordId": local[index][0], "instanceId": CHASSIS, "producerId": PRODUCER,
            "sequence": index + (2 if session else 1), "kind": "DATA", "definitionId": definition, "subsystemId": "engine",
            "occurredAt": occurrence, "timeValidity": "VALID", "appliedConfigVersion": version,
            "payload": {"value": original["payload"]["value"], "unit": unit, "quality": "VALID"}}
        if session:
            expected_record.update(schemaVersion=2, workSessionId=session, sessionSequence=1)
        assert original == expected_record, (index, original, expected_record)
        assert Decimal(original["payload"]["value"]) == Decimal(local[index][5]) == expected, index
        assert local[index][1:5] == (expected_record["sequence"], occurrence, version, definition)
        assert local[index][6:] == (unit, "VALID")


@dataclass(repr=False)
class Environment:
    folder: Path
    platform: list[str]
    auxiliary: list[str]
    management: list[str]
    accounts: dict[str, str]
    token: Path
    other: Path
    invalid: Path
    station: Callable
    query: Callable
    postgres: Callable
    initialize: Callable


@contextmanager
def environment(*, sessions=False):
    if not __debug__:
        raise RuntimeError("Run without Python optimization to enable assertions")
    pool = ipaddress.IPv4Network(os.environ.get("PFC_TEST_SUBNET", "10.251.111.0/24"))
    if pool.prefixlen != 24 or not pool.is_private:
        raise ValueError("Expected a private IPv4 /24 for the five test networks")
    subnets = pool.subnets(new_prefix=27)
    suffix = secrets.token_hex(6)
    with tempfile.TemporaryDirectory() as temp, ExitStack() as stack:
        folder = Path(temp)
        print("Building isolated projects", flush=True)
        platform = project(stack, folder, "platform", suffix, subnets)
        auxiliary = project(stack, folder, "auxiliary", suffix, subnets, sessions=sessions)
        run(*platform, "up", "-d", "--wait", "--no-build", timeout=300)
        management = [*platform, "run", "--rm", "-T", "--no-deps"]
        accounts = {f"PFC_DEMO_{role}_PASSWORD": secrets.token_hex(16)
                    for role in ("TECHNICIAN", "OWNER", "UNASSOCIATED_OWNER")}
        token = secret(folder, "station")
        other = secret(folder, "other")
        invalid = secret(folder, "invalid")

        def station(*args, credential=None, failure=False):
            mount = ["-v", f"{credential}:/run/secrets/station_token:ro"] if credential else []
            return run(*auxiliary, "run", "--rm", "-T", "--no-deps", *mount, "auxiliary", *args, failure=failure)

        def query(sql):
            # Only copy while no process is writing the local database.
            path = folder / "inspection.sqlite"
            run(*auxiliary, "cp", f"auxiliary:{DATABASE}", str(path))
            with closing(sqlite3.connect(f"file:{path}?mode=ro", uri=True)) as db:
                return db.execute(sql).fetchall()

        def postgres(sql):
            return run(*platform, "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "management",
                       "-v", "ON_ERROR_STOP=1", "-Atc", sql)

        def initialize():
            run(*management, "management", "load-demo-fixture")
            run(*management, *(arg for name in accounts for arg in ("-e", name)), "management",
                "load-demo-web-accounts", env={**os.environ, **accounts})
            provision = run(*management, "management", "provision-station", CHASSIS, PRODUCER,
                            *PERMISSIONS, data=token.read_text())
            run(*management, "management", "provision-station", CHASSIS, "other-station",
                *PERMISSIONS, data=other.read_text())
            if sessions:
                run(*management, "management", "assign-session-producer", CHASSIS, PRODUCER)
            station("provision-storage", DATABASE, CHASSIS, PRODUCER)
            return provision

        initialize()
        run(*auxiliary, "up", "-d", "--wait", "--no-build")
        networks = run("docker", "inspect", "--format", "{{json .NetworkSettings.Networks}}",
                       run(*auxiliary, "ps", "-q", "auxiliary"))
        assert list(json.loads(networks)) == [f"pfc-auxiliary-{suffix}_default"]
        yield Environment(folder, platform, auxiliary, management, accounts, token, other, invalid,
                          station, query, postgres, initialize)


def main():
    with environment() as env:
        folder, platform, auxiliary = env.folder, env.platform, env.auxiliary
        management, accounts, token = env.management, env.accounts, env.token
        other, invalid = env.other, env.invalid
        station, query, postgres = env.station, env.query, env.postgres

        def simulate(*options):
            output = station("simulate", "--simulation.base=" + BASE, *options)
            return re.search(r"runId=(\S+)", output)[1], output

        print("Checking configuration and one simulated hour", flush=True)
        assert "pendingReports=0" in station("prepare-configuration", credential=token)
        version, = query("SELECT applied_version FROM configuration_result WHERE result='APPLIED' AND confirmed=1")[0]
        assert version and postgres("SELECT result FROM management.configuration_result") == "APPLIED"
        sync = [*auxiliary, "-f", str(ROOT / "infrastructure/auxiliary/compose.sync.yaml")]
        settings = dict(os.environ, STATION_SECRET_PATH=str(token), STATION_RECORDS_INTERVAL="1s",
                        STATION_RECORDS_ATTEMPTS="1", STATION_RECORDS_MAX_RETRY_DELAY="4s")

        def start_sync():
            run(*sync, "up", "-d", "--force-recreate", "--wait", "--no-build", env=settings)

        run(*platform, "stop", "nginx")
        start_sync()
        first, output = simulate()
        assert "rpmReads=3600 coolantReads=1800 records=120" in output
        assert "state=COMPLETED" in station("simulation-status", "--simulation.id=" + first)
        records = ("SELECT record_id,sequence,occurred_at,applied_version,definition_id,value,unit,quality "
                   "FROM operational_record ORDER BY sequence")
        local = query(records)
        assert len(local) == len({row[0] for row in local}) == 120
        print("Restarting offline with 120 pending records", flush=True)
        start_sync()
        assert f"appliedConfigVersion={version} pendingReports=0" in station("configuration-status")
        # Stop automatic delivery for the independent checks with invalid credentials.
        run(*auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
        station("send-pending", "--station.records.attempts=1", credential=token, failure=True)
        assert query(records) == local
        assert query("SELECT instance_id,producer_id,last_sequence FROM station_identity") == [(CHASSIS, PRODUCER, 120)]
        assert query("SELECT count(*) FROM operational_record WHERE delivery='PENDING'") == [(120,)]
        run(*platform, "up", "-d", "--no-deps", "--wait", "--no-build", "nginx")
        for wrong in (invalid, other):
            assert "HTTP 403" in station("send-pending", credential=wrong, failure=True)
        assert not snapshot(platform)
        print("Checking initial delivery, latest measurements and replay", flush=True)
        run(*platform, "stop", "nginx")
        start_sync()
        assert "Record synchronization deferred" in run(*sync, "logs", "auxiliary", env=settings)
        run(*platform, "up", "-d", "--no-deps", "--wait", "--no-build", "nginx")
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            logs = run(*sync, "logs", "auxiliary", env=settings)
            if sum(map(int, re.findall(r"Summary\[confirmed=(\d+)", logs))) >= 120:
                break
            time.sleep(1)
        else:
            raise AssertionError("Automatic delivery did not recover after reconnection")
        run(*auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
        assert "confirmed=0" in station("send-pending", credential=token)
        receipts = ("SELECT record_id,status,storage_class FROM delivery_result ORDER BY attempt")
        accepted = [(row[0], "ACCEPTED", "OPERATIONAL") for row in local]
        assert sorted(query(receipts)) == sorted(accepted)
        accepted = query(receipts)
        originals = snapshot(platform)
        compare_scenario(originals, local, version)
        get = web_client(folder, accounts["PFC_DEMO_TECHNICIAN_PASSWORD"])
        legacy_history = web_measurements(get, originals)
        assert get("work-sessions/latest")["session"] is None
        assert "confirmed=120" in station("resend-run", "--simulation.id=" + first, credential=token)
        replayed = [(row[0], "ALREADY_STORED", "OPERATIONAL") for row in local]
        assert query(receipts) == accepted + replayed
        assert snapshot(platform) == originals
        print("Checking new identities, real time and continuous recovery", flush=True)
        second, output = simulate("--simulation.duration=PT10M")
        assert second != first and "rpmReads=600 coolantReads=300 records=20" in output
        new = query(records)
        assert new[:120] == local and len({r[0] for r in new}) == 140
        assert [r[1] for r in new[120:]] == list(range(121, 141))
        # Compare the persisted run start with Docker's timestamp on completion.
        # Container and JVM startup time must not count towards the six seconds.
        paced = run(*auxiliary, "run", "-d", "--no-deps", "auxiliary", "simulate",
                    "--simulation.base=" + BASE, "--simulation.mode=realtime", "--simulation.duration=PT6S")
        assert run("docker", "wait", paced, timeout=90) == "0"
        output = run("docker", "logs", "--timestamps", paced)
        completed = re.search(r"(?m)^(\S+) runId=(\S+) state=COMPLETED mode=REALTIME nextSecond=6 ", output)
        assert completed, "Missing the real-time completion report"
        [(run_id, started)] = query("SELECT run_id, started_at FROM simulation WHERE mode='REALTIME'")
        assert run_id == completed[2]
        assert instant(completed[1]) - instant(started) >= timedelta(seconds=6)
        assert "rpmReads=6 coolantReads=3 records=2" in output
        worker = run(*auxiliary, "run", "-d", "--no-deps", "auxiliary", "simulate", "--simulation.mode=continuous")
        for _ in range(30):
            if "runId=" in run("docker", "logs", worker):
                break
            time.sleep(1)
        status = station("simulation-status")
        active = re.search(r"runId=(\S+) state=RUNNING mode=CONTINUOUS nextSecond=(\d+)", status)
        assert active and int(active[2]) > 0
        run("docker", "stop", worker)
        before = query("SELECT next_second FROM simulation WHERE state='RUNNING'")[0][0]
        run(*auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
        resumed = station("simulation-status", "--simulation.id=" + active[1])
        assert int(re.search(r"nextSecond=(\d+)", resumed)[1]) > before
        stopped = station("stop-simulation", "--simulation.id=" + active[1]).splitlines()[-1]
        assert "state=STOPPED" in stopped
        run(*auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
        assert stopped in station("simulation-status", "--simulation.id=" + active[1])
        print("Checking assigned producer, session delivery and activity", flush=True)
        run(*management, "management", "assign-session-producer", CHASSIS, PRODUCER)
        legacy_count = query("SELECT count(*) FROM operational_record")[0][0]
        cycles = folder / "cycles.json"
        cycles.write_text(json.dumps({"services": {"auxiliary": {"environment": {
            "STATION_SESSIONS_ENABLED": "true", "STATION_SESSIONS_ACTIVITY_INTERVAL": "2s",
            "STATION_SESSIONS_SHUTDOWN_TIMEOUT": "30s"}}}}))
        auxiliary.extend(["-f", str(cycles)])
        sync.extend(["-f", str(cycles)])
        start_sync()
        run_id, stored = check_sessions(platform, station, token, originals, version, legacy_count)
        # Keep the next cycle powered, with only the manual sender writing the database.
        run(*auxiliary, "up", "-d", "--force-recreate", "--wait", "--no-build")
        first_cut = get("work-sessions/latest")
        next_start = station("power-on", "--simulation.at=" + NEXT_START)
        session = re.search(r"power=ON workSessionId=(\S+) sessionSequence=2 ", next_start)[1]
        assert session != stored[-1]["original"]["workSessionId"]
        assert "confirmed=1" in station("send-pending", credential=token)
        assert "confirmed=120" in station("resend-run", "--simulation.id=" + run_id, credential=token)
        delivered = query(receipts)
        assert delivered[:len(accepted + replayed)] == accepted + replayed
        data = stored[legacy_count + 1:-1]
        assert delivered[-120:] == [(item["original"]["recordId"], "ALREADY_STORED", "OPERATIONAL")
                                    for item in data]
        final = snapshot(platform)
        assert final[:-1] == stored
        latest = final[-1]["original"]
        assert latest["workSessionId"] == session and latest["sessionSequence"] == 2
        assert latest["definitionId"] == "station.session.started"
        print("Checking work session snapshots, measurements and current access", flush=True)
        history = check_web_sessions(get, data, first_cut, session)
        check_revocation(postgres, legacy_history, history)
        station("simulate", "--simulation.base=" + NEXT_START, "--simulation.duration=PT1S")
        print("Checking rejected configuration and revoked credential", flush=True)
        postgres("""INSERT INTO management.parameter_assignment
                    (type_id, parameter_key, instance_id, interval_seconds, valid_from)
                    VALUES ('embolsadora','engine.coolant_temperature.readInterval','000123',61,now())""")
        assert "INCONSISTENT_INTERVALS" in station("prepare-configuration", credential=token, failure=True)
        assert postgres("SELECT result FROM management.configuration_result ORDER BY received_at DESC LIMIT 1") == "REJECTED"
        assert f"appliedConfigVersion={version} pendingReports=0" in station("configuration-status")
        run(*management, "management", "revoke-station", CHASSIS, PRODUCER)
        assert "HTTP 403" in station("send-pending", credential=token, failure=True)
        assert "HTTP 403" in station("resend-run", "--simulation.id=" + first, credential=token, failure=True)
        post("work-sessions/activity", token, pulse(session, 2, 100), 403)
        assert snapshot(platform) == final
        assert query(receipts) == delivered
        check_legacy_producer(platform, other, stored)
    print("Compose acceptance passed")


if __name__ == "__main__":
    main()
