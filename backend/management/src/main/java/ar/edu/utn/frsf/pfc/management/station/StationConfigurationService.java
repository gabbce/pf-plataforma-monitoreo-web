package ar.edu.utn.frsf.pfc.management.station;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class StationConfigurationService {

    private final JdbcClient jdbc;
    private final StationCredentials credentials;
    private final JsonMapper json;

    StationConfigurationService(JdbcClient jdbc, StationCredentials credentials, JsonMapper json) {
        this.jdbc = jdbc;
        this.credentials = credentials;
        this.json = json;
    }

    @Transactional
    public Optional<Configuration> current(String instance, String producer, byte[] token) {
        authorize(instance, producer, StationOperation.CONFIGURATION_READ, token);
        // Serialize snapshot creation even when two different producers query the same machine.
        jdbc.sql("SELECT instance_id FROM machine_instance WHERE instance_id = :id FOR NO KEY UPDATE")
                .param("id", instance).query(String.class).single();
        return jdbc.sql("""
                WITH assignments AS (
                    SELECT a.*
                    FROM machine_instance m JOIN parameter_assignment a ON a.type_id = m.type_id
                    WHERE m.instance_id = :instance AND (a.instance_id IS NULL OR a.instance_id = m.instance_id)
                ), effective AS (
                    SELECT d.parameter_key, d.value_type, d.unit, selected.interval_seconds
                    FROM machine_instance m JOIN parameter_definition d ON d.type_id = m.type_id
                    LEFT JOIN LATERAL (
                        SELECT interval_seconds FROM assignments a
                        WHERE a.parameter_key = d.parameter_key
                          AND tstzrange(valid_from, valid_until, '[)') @> statement_timestamp()
                        ORDER BY instance_id IS NULL LIMIT 1
                    ) selected ON true
                    WHERE m.instance_id = :instance
                ), period AS (
                    SELECT max(boundary) FILTER (WHERE boundary <= statement_timestamp()) AS valid_from,
                           min(boundary) FILTER (WHERE boundary > statement_timestamp()) AS valid_until
                    FROM assignments CROSS JOIN LATERAL (VALUES (valid_from), (valid_until)) AS dates(boundary)
                )
                SELECT valid_from, valid_until, parameters::text
                FROM period CROSS JOIN (
                    SELECT jsonb_object_agg(parameter_key, jsonb_build_object(
                        'value', interval_seconds, 'type', value_type, 'unit', unit, 'minimum', 1)) AS parameters
                    FROM effective HAVING count(*) > 0 AND count(*) = count(interval_seconds)
                ) complete
                """).param("instance", instance)
                .query((row, index) -> new Snapshot(row.getObject(1, OffsetDateTime.class),
                        row.getObject(2, OffsetDateTime.class), row.getString(3)))
                .optional().map(snapshot -> version(instance, snapshot));
    }

    private Configuration version(String instance, Snapshot snapshot) {
        var version = jdbc.sql("""
                SELECT config_version FROM configuration_version
                WHERE instance_id = :instance AND valid_from = :start AND valid_until IS NOT DISTINCT FROM :end
                    AND parameters = CAST(:parameters AS jsonb)
                """).param("instance", instance).param("start", snapshot.start()).param("end", snapshot.end())
                .param("parameters", snapshot.parameters()).query(String.class).optional()
                .orElseGet(() -> jdbc.sql("""
                        INSERT INTO configuration_version (instance_id, valid_from, valid_until, parameters)
                        VALUES (:instance, :start, :end, CAST(:parameters AS jsonb)) RETURNING config_version
                        """).param("instance", instance).param("start", snapshot.start()).param("end", snapshot.end())
                        .param("parameters", snapshot.parameters()).query(String.class).single());
        return new Configuration(instance, version, snapshot.start(), snapshot.end(), json.readTree(snapshot.parameters()));
    }

    @Transactional
    public boolean report(Report report, byte[] token) {
        authorize(report.instanceId(), report.producerId(), StationOperation.CONFIGURATION_RESULTS_WRITE, token);
        var inserted = jdbc.sql("""
                INSERT INTO configuration_result (instance_id, result_id, producer_id, config_version, result,
                    applied_config_version, reason, reported_at)
                SELECT :instanceId, :resultId, :producerId, :configVersion, :result,
                       :appliedConfigVersion, :reason, :reportedAt
                FROM configuration_version v
                WHERE v.instance_id = :instanceId AND v.config_version = :configVersion
                    AND (CAST(:appliedConfigVersion AS text) IS NULL OR EXISTS (
                        SELECT 1 FROM configuration_version a
                        WHERE a.instance_id = :instanceId AND a.config_version = :appliedConfigVersion))
                ON CONFLICT (instance_id, result_id) DO NOTHING
                """).paramSource(report).update();
        if (inserted == 1) {
            return true;
        }
        // A separate statement also sees the committed winner of a concurrent insert.
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM configuration_result WHERE instance_id = :instanceId AND result_id = :resultId
                        AND producer_id = :producerId AND config_version = :configVersion AND result = :result
                        AND applied_config_version IS NOT DISTINCT FROM :appliedConfigVersion
                        AND reason IS NOT DISTINCT FROM :reason AND reported_at IS NOT DISTINCT FROM :reportedAt
                )
                """).paramSource(report).query(Boolean.class).single();
    }

    private void authorize(String instance, String producer, StationOperation operation, byte[] token) {
        if (!credentials.authorizeAndRecordContact(instance, producer, operation, token)) {
            throw new AccessDeniedException("Station operation denied");
        }
    }

    private record Snapshot(OffsetDateTime start, OffsetDateTime end, String parameters) {
    }

    record Configuration(String instanceId, String configVersion, OffsetDateTime validFrom, OffsetDateTime validUntil,
            JsonNode parameters) {
    }

    record Report(String instanceId, String producerId, String resultId, String configVersion, String result,
            String appliedConfigVersion, String reason, OffsetDateTime reportedAt) {
    }
}
