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
from contextlib import ExitStack, closing
from datetime import datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[2]
BASE = "2026-01-15T12:00:00Z"
PORT = int(os.environ.get("PFC_TEST_PORT", "8095"))
CHASSIS = "000123"
PRODUCER = "station-01"
DATABASE = "/var/lib/station/station.sqlite"
PERMISSIONS = ["CONFIGURATION_READ", "CONFIGURATION_RESULTS_WRITE", "RECORDS_WRITE"]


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


def project(stack, folder, name, suffix, subnets):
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


def snapshot(platform):
    script = """
        const db = new Mongo("mongodb://localhost").getDB("records");
        db.getSiblingDB("admin").auth("root", require("fs").readFileSync("/run/secrets/mongo_password","utf8"));
        print(EJSON.stringify(db.operational_records.find({}, {_id:0, original:1, receivedAt:1, storageClass:1})
            .sort({"original.sequence":1}).toArray(), {relaxed:true}));
    """
    return json.loads(run(*platform, "exec", "-T", "mongodb", "mongosh", "--nodb", "--quiet", "--eval", script))


def web_measurements(folder, password, originals, postgres):
    cookies = str(folder / "cookies")
    curl = ["curl", "-sS", "--max-time", "20", "--noproxy", "*", "-b", cookies, "-c", cookies]
    api = f"http://localhost:{PORT}/api/v1"
    csrf = json.loads(run(*curl, "-f", api + "/auth/csrf"))["token"]
    run(*curl, "-f", "-H", "Content-Type: application/json", "-H", "X-CSRF-TOKEN: " + csrf,
        "--data-binary", "@-", api + "/auth/session",
        data=json.dumps({"identifier": "tecnico-ejemplo", "password": password}))
    result = json.loads(run(*curl, "-f", api + f"/machines/{CHASSIS}/measurements/latest"), parse_float=Decimal)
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

    def history(definition, page, chassis=CHASSIS, status=200):
        query = urlencode({"definitionId": definition, "from": BASE, "to": "2026-01-15T13:00:00Z",
                           "page": page, "asOf": result["asOf"]})
        url = api + f"/machines/{chassis}/measurements/history?" + query
        body, code = run(*curl, "-w", "\\n%{http_code}", url).rsplit("\n", 1)
        assert int(code) == status, (page, status, code)
        return json.loads(body, parse_float=Decimal)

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

    outside = history("engine.rpm", 2**31)
    assert outside["page"] == 2**31 and outside["total"] == 60 and outside["items"] == []
    denied = history("engine.rpm", 1, chassis="123", status=403)
    assert denied["code"] == "ACCESS_DENIED" and set(denied) == {"type", "title", "status", "code"}
    assert history("engine.rpm", 1)["total"] == 60
    # Revoke only the permission in the disposable fixture, keeping the same session and cut.
    postgres("""DELETE FROM management.web_role_permission
                WHERE role_id = 'TECHNICAL_SERVICE' AND permission_id = 'MACHINE_READ'""")
    assert history("engine.rpm", 2, status=403) == denied


def compare_scenario(originals, local, version):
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
            "sequence": index + 1, "kind": "DATA", "definitionId": definition, "subsystemId": "engine",
            "occurredAt": occurrence, "timeValidity": "VALID", "appliedConfigVersion": version,
            "payload": {"value": original["payload"]["value"], "unit": unit, "quality": "VALID"}}
        assert original == expected_record, (index, original, expected_record)
        assert Decimal(original["payload"]["value"]) == Decimal(local[index][5]) == expected, index
        assert local[index][1:5] == (index + 1, occurrence, version, definition)
        assert local[index][6:] == (unit, "VALID")


def main():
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
        auxiliary = project(stack, folder, "auxiliary", suffix, subnets)
        run(*platform, "up", "-d", "--wait", "--no-build", timeout=300)
        management = [*platform, "run", "--rm", "-T", "--no-deps"]
        run(*management, "management", "load-demo-fixture")
        accounts = {f"PFC_DEMO_{role}_PASSWORD": secrets.token_hex(16)
                    for role in ("TECHNICIAN", "OWNER", "UNASSOCIATED_OWNER")}
        run(*management, *(arg for name in accounts for arg in ("-e", name)), "management",
            "load-demo-web-accounts", env={**os.environ, **accounts})
        token = secret(folder, "station")
        other = secret(folder, "other")
        invalid = secret(folder, "invalid")
        for producer, credential in [(PRODUCER, token), ("other-station", other)]:
            run(*management, "management", "provision-station", CHASSIS, producer, *PERMISSIONS,
                data=credential.read_text())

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

        def simulate(*options):
            output = station("simulate", "--simulation.base=" + BASE, *options)
            return re.search(r"runId=(\S+)", output)[1], output

        station("provision-storage", DATABASE, CHASSIS, PRODUCER)
        run(*auxiliary, "up", "-d", "--wait", "--no-build")
        networks = run("docker", "inspect", "--format", "{{json .NetworkSettings.Networks}}",
                       run(*auxiliary, "ps", "-q", "auxiliary"))
        assert list(json.loads(networks)) == [f"pfc-auxiliary-{suffix}_default"]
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
        web_measurements(folder, accounts["PFC_DEMO_TECHNICIAN_PASSWORD"], originals, postgres)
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
        started = time.monotonic()
        _, output = simulate("--simulation.mode=realtime", "--simulation.duration=PT6S")
        assert time.monotonic() - started >= 6 and "mode=REALTIME nextSecond=6" in output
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
        print("Checking rejected configuration and revoked credential", flush=True)
        postgres("""INSERT INTO management.parameter_assignment
                    (type_id, parameter_key, instance_id, interval_seconds, valid_from)
                    VALUES ('embolsadora','engine.coolant_temperature.readInterval','000123',61,now())""")
        assert "INCONSISTENT_INTERVALS" in station("prepare-configuration", credential=token, failure=True)
        assert postgres("SELECT result FROM management.configuration_result ORDER BY received_at DESC LIMIT 1") == "REJECTED"
        assert f"appliedConfigVersion={version} pendingReports=0" in station("configuration-status")
        run(*management, "management", "revoke-station", CHASSIS, PRODUCER)
        assert "HTTP 403" in station("send-pending", credential=token, failure=True)
        assert snapshot(platform) == originals
        assert query(receipts) == accepted + replayed
    print("Compose acceptance passed")


if __name__ == "__main__":
    main()
