"""Check the repeatable P1 setup before starting any power cycle or acquisition."""

import json

from test_compose import BASE, CHASSIS, PERMISSIONS, PRODUCER, environment, web_client


def inventory(e):
    # Compare the initialized catalog and grants without exporting passwords or credential digests.
    tables = (
        "machine_type", "machine_instance", "subsystem_definition", "record_definition",
        "data_definition", "data_source", "data_source_binding", "parameter_definition",
        "parameter_assignment", "web_user", "web_role", "web_permission", "web_user_role",
        "web_role_permission", "web_machine_association", "station_credential",
        "station_credential_operation", "station_session_producer", "configuration_version",
        "configuration_result", "audit_record",
    )
    counts = dict(json.loads(e.postgres("SELECT json_build_array(" + ", ".join(
        f"json_build_array('{table}', (SELECT count(*) FROM management.{table}))" for table in tables
    ) + ")")))
    assert all(counts.values()), counts
    assert counts["machine_instance"] == counts["station_session_producer"] == 1
    assert counts["web_user"] == 3 and counts["data_definition"] == 2
    assert counts["configuration_version"] == counts["configuration_result"] == 1
    audit = e.postgres("SELECT audit_id, action, element_type, element_id FROM management.audit_record ORDER BY audit_id")
    grants = e.postgres("""
        SELECT c.instance_id, c.producer_id, o.operation
        FROM management.station_session_producer s
        JOIN management.station_credential c USING (instance_id, producer_id)
        JOIN management.station_credential_operation o USING (credential_id)
        WHERE c.revoked_at IS NULL ORDER BY o.operation
    """)
    assert grants.splitlines() == [f"{CHASSIS}|{PRODUCER}|{op}" for op in sorted(PERMISSIONS)]
    return counts, audit


def configuration(e):
    rows = e.query("""
        SELECT i.instance_id, i.producer_id, i.last_sequence, s.applied_version, v.document, r.result_id,
               r.result, r.confirmed, (SELECT count(*) FROM configuration_result),
               (SELECT count(*) FROM configuration_version), (SELECT count(*) FROM operational_record),
               (SELECT count(*) FROM work_session)
        FROM station_identity i CROSS JOIN configuration_state s
        JOIN configuration_version v ON v.version = s.applied_version
        JOIN configuration_result r ON r.version = v.version AND r.applied_version = v.version
    """)
    assert len(rows) == 1
    instance, producer, sequence, version, document, result_id, *state = rows[0]
    assert (instance, producer, sequence) == (CHASSIS, PRODUCER, 0)
    assert state == ["APPLIED", 1, 1, 1, 0, 0]
    assert version and result_id
    intervals = {
        "engine.rpm.readInterval": 1, "engine.coolant_temperature.readInterval": 2,
        "engine.rpm.recordInterval": 60, "engine.coolant_temperature.recordInterval": 60,
    }
    expected = {key: {"value": seconds, "type": "INTEGER", "unit": "s", "minimum": 1}
                for key, seconds in intervals.items()}
    offer = json.loads(document)
    assert offer["instanceId"] == CHASSIS and offer["configVersion"] == version
    assert offer["validFrom"] == BASE and offer.get("validUntil") is None
    assert offer["parameters"] == expected
    central = central_configuration(e)
    assert central[:-1] == [CHASSIS, PRODUCER, version, expected, result_id, "APPLIED", version]
    assert central[-1]
    assert f"appliedConfigVersion={version} pendingReports=0" in e.station("configuration-status")
    return rows, central


def central_configuration(e):
    return json.loads(e.postgres("""
        SELECT json_build_array(v.instance_id, r.producer_id, v.config_version, v.parameters,
                                r.result_id, r.result, r.applied_config_version, r.received_at)
        FROM management.configuration_version v
        JOIN management.configuration_result r USING (instance_id, config_version)
    """))


def verify(e):
    print("Checking the initial configuration and the confirmed report", flush=True)
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    initial = configuration(e)
    entities = inventory(e)

    print("Repeating initialization with the same identities, volumes and secrets", flush=True)
    assert "ALREADY_EXISTS" in e.initialize()
    assert inventory(e) == entities
    assert configuration(e) == initial
    assert "pendingReports=0" in e.station("prepare-configuration", credential=e.token)
    assert configuration(e) == initial
    assert inventory(e) == entities

    get = web_client(e.folder, e.accounts["PFC_DEMO_TECHNICIAN_PASSWORD"])
    assert get("work-sessions/latest")["session"] is None


if __name__ == "__main__":
    with environment(sessions=True) as isolated:
        verify(isolated)
    print("P1 preparation passed")
