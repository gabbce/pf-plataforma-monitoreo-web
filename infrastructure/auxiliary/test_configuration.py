"""Run the packaged Station, Gateway and Management against an isolated PostgreSQL."""

import http.client
import json
import os
import secrets
import socket
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import ExitStack, closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
POSTGRES = "postgres:19.0-trixie@sha256:bb6e70add742cd868fb62cb3b2f67d1dd2bdd2b65a521e778420748753687c60"


def jar(module):
    path, = (ROOT / module / "target").glob("*-SNAPSHOT.jar")
    return ["java", "-jar", str(path)]


def run(*args, env=None, data=None):
    return subprocess.run(args, env=env, input=data, text=True, capture_output=True,
                          timeout=90, check=True).stdout.strip()


def start(stack, module, env):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    process = stack.enter_context(subprocess.Popen(
        jar(module), env=dict(env, SERVER_PORT=str(port), SERVER_ADDRESS="127.0.0.1"),
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
    stack.callback(process.terminate)
    for _ in range(120):
        if process.poll() is not None:
            break
        try:
            with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=2)) as client:
                client.request("GET", "/actuator/health")
                if client.getresponse().status == 200:
                    return port
        except OSError:
            pass
        time.sleep(0.5)
    raise RuntimeError(f"Failed to start {module}")


def records_service(stack, management_url, config):
    image = "mongo:9.0.8-resolute@sha256:1c2e2674ed3adde7edcfe83f7a7a5cbe0204521161d4199ab34e9ec3da2db5c4"
    root, password = secrets.token_hex(24), secrets.token_hex(24)
    container = run("docker", "run", "--rm", "-d", "--tmpfs", "/data/db", "--hostname", "mongodb",
                    "-p", "127.0.0.1::27017", "-e", "MONGO_INITDB_ROOT_USERNAME=root",
                    "-e", "MONGO_INITDB_ROOT_PASSWORD", image, env=dict(os.environ, MONGO_INITDB_ROOT_PASSWORD=root))
    stack.callback(run, "docker", "stop", container)
    port = run("docker", "port", container, "27017/tcp").split(":")[-1]
    execute = ["docker", "exec", "-i", container]
    shell = [*execute, "mongosh", "--quiet", "--nodb", "--eval"]
    for _ in range(60):
        if subprocess.run([*shell, 'new Mongo("mongodb://mongodb/?serverSelectionTimeoutMS=1000")'],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
            break
        time.sleep(0.5)
    run(*execute, "mkdir", "-p", "/run/secrets")
    for name, value in (("mongo_password", root), ("records_mongo_password", password)):
        run(*execute, "sh", "-c", f"umask 077; cat > /run/secrets/{name}", data=value)
    run(*shell, (ROOT / "infrastructure/platform/provision-records.js").read_text())
    service = start(stack, "backend/records", dict(
        os.environ, PFC_INTERNAL_MANAGEMENT_URL=management_url, SPRING_CONFIG_IMPORT=config,
        SPRING_MONGODB_HOST="127.0.0.1", SPRING_MONGODB_PORT=port, SPRING_MONGODB_USERNAME="records_app",
        SPRING_MONGODB_PASSWORD=password, SPRING_MONGODB_AUTHENTICATION_DATABASE="records"))

    def snapshot():
        return json.loads(run(*shell, """
            const db = new Mongo("mongodb://mongodb").getDB("records");
            db.auth("records_app", require("fs").readFileSync("/run/secrets/records_mongo_password","utf8"));
            print(JSON.stringify(db.operational_records.find({}, {_id:0, original:1, receivedAt:1, storageClass:1})
                .sort({recordId:1}).toArray()));
        """))

    return service, snapshot


def main():
    management = jar("backend/management")
    auxiliary = jar("station/auxiliary")
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        folder = Path(tmp)
        admin = secrets.token_hex(24)
        password = secrets.token_hex(24)
        container = run("docker", "run", "--rm", "-d", "--tmpfs", "/var/lib/postgresql",
                        "-p", "127.0.0.1::5432", "-e", "POSTGRES_DB=management", "-e", "POSTGRES_PASSWORD",
                        "-e", "POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256",
                        POSTGRES, env=dict(os.environ, POSTGRES_PASSWORD=admin))
        stack.callback(run, "docker", "stop", container)
        port = run("docker", "port", container, "5432/tcp").split(":")[-1]
        execute = ["docker", "exec", "-i", container]
        for _ in range(60):
            if subprocess.run([*execute, "pg_isready", "-q", "-h", "127.0.0.1", "-U", "postgres",
                               "-d", "management"]).returncode == 0:
                break
            time.sleep(0.5)
        run(*execute, "mkdir", "-p", "/run/secrets")
        for name, secret in (("postgres_password", admin), ("management_db_password", password)):
            run(*execute, "sh", "-c", f"umask 077; cat > /run/secrets/{name}", data=secret)
        run(*execute, "sh", "-c", "cat > /tmp/provision-management.sh",
            data=(ROOT / "infrastructure/platform/provision-management.sh").read_text())
        run(*execute, "env", "PGHOST=127.0.0.1", "sh", "/tmp/provision-management.sh")
        central = dict(os.environ, SPRING_DATASOURCE_URL=f"jdbc:postgresql://127.0.0.1:{port}/management",
                       SPRING_DATASOURCE_USERNAME="management_app", SPRING_DATASOURCE_PASSWORD=password)
        records = sys.argv[1:] == ["--records"]
        if records:
            config = folder / "internal"
            config.mkdir()
            (config / "pfc.internal.records-token").write_text(secrets.token_hex(32))
        run(*management, "load-demo-fixture", env=central)
        token = secrets.token_hex(32)
        run(*management, "provision-station", "000123", "test-station", "CONFIGURATION_READ",
            "CONFIGURATION_RESULTS_WRITE", *(["RECORDS_WRITE"] if records else []), env=central, data=token)
        if records:
            central["SPRING_CONFIG_IMPORT"] = f"configtree:{config}/"
        management_port = start(stack, "backend/management", central)
        routes = dict(os.environ, PLATFORM_MANAGEMENT_URL=f"http://127.0.0.1:{management_port}")
        if records:
            service, snapshot = records_service(stack, routes["PLATFORM_MANAGEMENT_URL"], central["SPRING_CONFIG_IMPORT"])
            routes["PLATFORM_RECORDS_URL"] = f"http://127.0.0.1:{service}"
        gateway = start(stack, "infrastructure/api-gateway", routes)
        db = folder / "station.sqlite"
        credential = folder / "token"
        credential.write_text(token)
        run(*auxiliary, "provision-storage", str(db), "000123", "test-station")
        station = dict(os.environ, STATION_STORAGE_SQLITE_PATH=str(db), STATION_INSTANCE_ID="000123",
                       STATION_PRODUCER_ID="test-station", STATION_TOKEN_FILE=str(credential),
                       STATION_PLATFORM_URL=f"http://127.0.0.1:{gateway}")

        def command(action, success=True, *args):
            result = subprocess.run([*auxiliary, action, *args], env=station, timeout=60,
                                    capture_output=True, text=True)
            output = result.stdout + result.stderr
            assert token not in output
            assert (result.returncode == 0) == success, f"{action} failed its expected exit status"
            return output

        def receipt():
            return run(*execute, "psql", "-U", "postgres", "-d", "management", "-Atc",
                       "SELECT result_id, received_at, result FROM management.configuration_result ORDER BY received_at")

        # Forward the first report to the real Gateway but lose the committed acknowledgement.
        class LoseAck(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def forward(self):
                with closing(http.client.HTTPConnection("127.0.0.1", gateway, timeout=40)) as client:
                    body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                    client.request(self.command, self.path, body,
                                   {"Authorization": self.headers["Authorization"], "Content-Type": "application/json"})
                    response = client.getresponse()
                    data = response.read()
                    if self.path == "/integration/v1/records" and response.status == 200:
                        batches.append(json.loads(body)["records"])
                        receipts.extend(json.loads(data)["results"])
                        if len(batches) == 2:
                            return
                    if self.command == "POST" and response.status == 204:
                        return
                    self.send_response(response.status)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(data)

            do_GET = do_POST = forward

        with ThreadingHTTPServer(("127.0.0.1", 0), LoseAck) as proxy:
            threading.Thread(target=proxy.serve_forever, daemon=True).start()
            station["STATION_PLATFORM_URL"] = f"http://127.0.0.1:{proxy.server_port}"
            try:
                command("prepare-configuration", False)
            finally:
                proxy.shutdown()
        with closing(sqlite3.connect(db)) as local:
            result_id, version, confirmed = local.execute(
                "SELECT result_id, applied_version, confirmed FROM configuration_result").fetchone()
            assert not confirmed and version
            first = receipt()
            assert first.startswith(result_id + "|") and first.endswith("|APPLIED")
            assert "pendingReports=1" in command("configuration-status")
            station["STATION_PLATFORM_URL"] = f"http://127.0.0.1:{gateway}"
            assert "pendingReports=0" in command("retry-configuration")
            assert version in command("prepare-configuration")
            assert receipt() == first
            assert local.execute("SELECT count(*) FROM configuration_result").fetchone() == (1,)
            if records:
                command("simulate", True, "--simulation.base=2026-01-15T12:00:00Z")
                run_id, = local.execute("SELECT run_id FROM scenario_run").fetchone()
                batches, receipts = [], []
                station["STATION_REQUEST_TIMEOUT"] = "45s"
                with ThreadingHTTPServer(("127.0.0.1", 0), LoseAck) as proxy:
                    threading.Thread(target=proxy.serve_forever, daemon=True).start()
                    station["STATION_PLATFORM_URL"] = f"http://127.0.0.1:{proxy.server_port}"
                    try:
                        output = command("send-pending", False, "--station.records.attempts=1")
                    finally:
                        proxy.shutdown()
                assert list(map(len, batches)) == [100, 20], (list(map(len, batches)), receipts[:1],
                                                            [line for line in output.splitlines() if "Exception" in line][:4])
                assert len(receipts) == 120 and all(r["status"] == "ACCEPTED" and r["storageClass"] == "OPERATIONAL"
                                                    for r in receipts), receipts[:1]
                assert dict(local.execute("SELECT delivery,count(*) FROM operational_record GROUP BY delivery")) == {
                    "CONFIRMED": 100, "PENDING": 20}
                originals = snapshot()
                assert len(originals) == 120 and all(r["storageClass"] == "OPERATIONAL" for r in originals)
                station["STATION_PLATFORM_URL"] = f"http://127.0.0.1:{gateway}"
                credential.write_text(secrets.token_hex(32))
                assert "HTTP 403" in command("send-pending", False)
                credential.write_text(token)
                assert "confirmed=20" in command("send-pending")
                assert "confirmed=0" in command("send-pending")
                assert "confirmed=120" in command("resend-run", True, "--simulation.id=" + run_id)
                assert dict(local.execute("SELECT status,count(*) FROM delivery_result GROUP BY status")) == {
                    "ACCEPTED": 100, "ALREADY_STORED": 140}
                changed = batches[0][0]
                changed["payload"]["value"] += 1
                with closing(http.client.HTTPConnection("127.0.0.1", gateway, timeout=10)) as client:
                    client.request("POST", "/integration/v1/records", json.dumps({"records": [changed]}),
                                   {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
                    response = client.getresponse()
                    assert response.status == 200
                    assert json.loads(response.read())["results"] == [
                        {"recordId": changed["recordId"], "status": "REJECTED", "reason": "RECORD_ID_CONFLICT"}]
                assert snapshot() == originals
                print("Station records delivery, recovery, replay and conflict passed")
            run(*execute, "psql", "-U", "postgres", "-d", "management", "-v", "ON_ERROR_STOP=1", "-c",
                """INSERT INTO management.parameter_assignment
                   (type_id, parameter_key, instance_id, interval_seconds, valid_from)
                   VALUES ('embolsadora','engine.coolant_temperature.readInterval','000123',61,now())""")
            assert "INCONSISTENT_INTERVALS" in command("prepare-configuration", False)
            assert receipt().splitlines()[-1].endswith("|REJECTED")
            assert version in command("configuration-status")
            credential.write_text(secrets.token_hex(32))
            assert "HTTP 403" in command("prepare-configuration", False)
            credential.write_text(token)
            run(*management, "revoke-station", "000123", "test-station", env=central)
            assert "HTTP 403" in command("prepare-configuration", False)
            assert version in command("configuration-status")
            assert token.encode() not in db.read_bytes()
        print("Station, Gateway, Management and PostgreSQL configuration exchange passed")


if __name__ == "__main__":
    main()
