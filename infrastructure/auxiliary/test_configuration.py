"""Run the packaged Station, Gateway and Management against an isolated PostgreSQL."""

import http.client
import os
import secrets
import socket
import sqlite3
import subprocess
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
        run(*management, "load-demo-fixture", env=central)
        token = secrets.token_hex(32)
        run(*management, "provision-station", "000123", "test-station", "CONFIGURATION_READ",
            "CONFIGURATION_RESULTS_WRITE", env=central, data=token)
        management_port = start(stack, "backend/management", central)
        gateway = start(stack, "infrastructure/api-gateway", dict(
            os.environ, PLATFORM_MANAGEMENT_URL=f"http://127.0.0.1:{management_port}"))
        db = folder / "station.sqlite"
        credential = folder / "token"
        credential.write_text(token)
        run(*auxiliary, "provision-storage", str(db), "000123", "test-station")
        station = dict(os.environ, STATION_STORAGE_SQLITE_PATH=str(db), STATION_INSTANCE_ID="000123",
                       STATION_PRODUCER_ID="test-station", STATION_TOKEN_FILE=str(credential),
                       STATION_PLATFORM_URL=f"http://127.0.0.1:{gateway}")

        def command(action, success=True):
            result = subprocess.run([*auxiliary, action], env=station, timeout=60,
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
                with closing(http.client.HTTPConnection("127.0.0.1", gateway, timeout=10)) as client:
                    body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                    client.request(self.command, self.path, body,
                                   {"Authorization": self.headers["Authorization"], "Content-Type": "application/json"})
                    response = client.getresponse()
                    data = response.read()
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
