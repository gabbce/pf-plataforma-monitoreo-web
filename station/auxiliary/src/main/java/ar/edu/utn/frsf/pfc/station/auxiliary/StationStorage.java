package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.number;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.query;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.required;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.update;

@Component
@ConditionalOnProperty(name = "station.storage.sqlite-path")
final class StationStorage {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final SqliteDatabase database;
    private final Path path;

    @Autowired
    StationStorage(@Value("${station.storage.sqlite-path}") String path,
            @Value("${station.instance-id}") String instance, @Value("${station.producer-id}") String producer)
            throws SQLException {
        this.path = Path.of(path);
        database = new SqliteDatabase(this.path, instance, producer);
        database.recover();
    }

    private StationStorage(Path path, SqliteDatabase database) {
        this.path = path;
        this.database = database;
    }

    // Shutdown only operates on an existing powered database. Do not run startup
    // migrations or a full integrity scan ahead of the bounded close transaction.
    static StationStorage forShutdown(Path path, String instance, String producer) {
        return new StationStorage(path, new SqliteDatabase(path, instance, producer));
    }

    StationStorage withTimeout(Duration timeout) {
        return new StationStorage(path, database.withTimeout(timeout));
    }

    WorkSessions sessions() {
        return new WorkSessions(database);
    }

    Path path() {
        return path;
    }

    void check() throws SQLException {
        database.check();
    }

    record Identity(String instanceId, String producerId, long lastSequence) {
    }

    Identity identity() throws SQLException {
        return database.read(db -> query(db, "SELECT instance_id, producer_id, last_sequence FROM station_identity",
                row -> new Identity(row.getString(1), row.getString(2), row.getLong(3))).getFirst());
    }

    record Configuration(String version, String document) {
    }

    record Report(String resultId, String version, String result, String appliedVersion, String reason,
            Instant reportedAt, boolean confirmed) {
    }

    Optional<Configuration> applied() throws SQLException {
        return database.read(db -> query(db, """
                SELECT version, document FROM configuration_version
                JOIN configuration_state ON version = applied_version
                """, row -> new Configuration(row.getString(1), row.getString(2))).stream().findFirst());
    }

    // A null rejection reason means the caller validated and accepted the complete configuration.
    boolean decide(Configuration offered, String resultId, Instant reportedAt, String rejection) throws SQLException {
        return decide(offered, resultId, reportedAt, rejection, sessions().permit());
    }

    boolean decide(Configuration offered, String resultId, Instant reportedAt, String rejection,
            WorkSessions.Permit permit) throws SQLException {
        return database.write(db -> {
            permit.check(db);
            int created = update(db, "INSERT INTO configuration_version VALUES (?, ?) ON CONFLICT(version) DO NOTHING",
                    required(offered.version()), offered.document());
            if (created == 0) {
                var saved = query(db, "SELECT document FROM configuration_version WHERE version = ?",
                        row -> row.getString(1), offered.version()).getFirst();
                if (!JSON.readTree(saved).equals(JSON.readTree(offered.document()))) {
                    throw new SQLException("Configuration version already has different content");
                }
                // Compare under the writer lock, including decisions made by another process.
                if (number(db, "SELECT count(*) FROM configuration_state WHERE applied_version = ?",
                        offered.version()) == 1) {
                    if (rejection != null) {
                        throw new SQLException("Cannot reject the currently applied version");
                    }
                    return false;
                }
                if (rejection != null && number(db, """
                        SELECT EXISTS (SELECT 1 FROM configuration_result r CROSS JOIN configuration_state s
                            WHERE r.version = ? AND r.result = 'REJECTED' AND r.reason = ?
                              AND r.applied_version IS s.applied_version)
                        """, offered.version(), rejection) == 1) {
                    return false;
                }
            }
            if (rejection == null) {
                update(db, "UPDATE configuration_state SET applied_version = ? WHERE id = 1", offered.version());
            }
            int inserted = update(db, """
                    INSERT INTO configuration_result (result_id, version, result, applied_version, reason, reported_at)
                    SELECT ?, ?, ?, applied_version, ?, ? FROM configuration_state WHERE id = 1
                    """, required(resultId), offered.version(), rejection == null ? "APPLIED" : "REJECTED",
                    rejection, reportedAt == null ? null : reportedAt.toString());
            if (inserted != 1) {
                throw new SQLException("Missing configuration state");
            }
            return true;
        });
    }

    List<Report> reports(boolean pendingOnly) throws SQLException {
        return database.read(db -> query(db, """
                SELECT result_id, version, result, applied_version, reason, reported_at, confirmed
                FROM configuration_result WHERE confirmed = 0 OR ? = 0 ORDER BY decision
                """, row -> new Report(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                row.getString(5), row.getString(6) == null ? null : Instant.parse(row.getString(6)),
                row.getBoolean(7)), pendingOnly ? 1 : 0));
    }

    void confirmReport(String resultId) throws SQLException {
        database.write(db -> {
            if (update(db, "UPDATE configuration_result SET confirmed = 1 WHERE result_id = ?", resultId) != 1) {
                throw new SQLException("Unknown configuration report");
            }
            return null;
        });
    }

    record Run(String runId, Instant baseTime, String scenario, long nextPosition) {
    }

    void start(String runId, Instant baseTime, String scenario) throws SQLException {
        database.write(db -> update(db, "INSERT INTO scenario_run (run_id, base_time, scenario) VALUES (?, ?, ?)",
                required(runId), baseTime.toString(), scenario));
    }

    List<Run> runs() throws SQLException {
        return database.read(db -> query(db, """
                SELECT run_id, base_time, scenario, next_position FROM scenario_run ORDER BY rowid
                """, row -> new Run(row.getString(1), Instant.parse(row.getString(2)), row.getString(3), row.getLong(4))));
    }

    record Sample(String recordId, Instant occurredAt, String appliedVersion, String definitionId,
            String subsystemId, BigDecimal value, String unit, String quality) {
    }

    record Original(String runId, long position, long sequence, Sample sample, String delivery,
            String workSessionId, long sessionSequence) {
        Original(String runId, long position, long sequence, Sample sample, String delivery) {
            this(runId, position, sequence, sample, delivery, null, 0);
        }

        boolean event() {
            return runId == null;
        }
    }

    SimulationStore simulations() {
        return new SimulationStore(database);
    }

    long append(String runId, long position, Sample sample) throws SQLException {
        return database.write(db -> append(db, runId, position, sample));
    }

    static long nextSequence(Connection db) throws SQLException {
        update(db, "UPDATE station_identity SET last_sequence = last_sequence + 1");
        return number(db, "SELECT last_sequence FROM station_identity");
    }

    static long append(Connection db, String runId, long position, Sample sample) throws SQLException {
        var session = WorkSessions.forAcquisition(db, sample.occurredAt());
        if (update(db, """
                UPDATE scenario_run SET next_position = next_position + 1
                WHERE run_id = ? AND next_position = ?
                  AND (SELECT work_session_id FROM simulation WHERE run_id = scenario_run.run_id) IS ?
                """, runId, position, session) != 1) {
            throw new SQLException("Unknown run, stale position or incompatible session");
        }
        long sequence = nextSequence(db);
        int inserted = update(db, """
                INSERT INTO operational_record (sequence, record_id, run_id, position, occurred_at,
                    applied_version, definition_id, subsystem_id, value, unit, quality, work_session_id, session_sequence)
                SELECT ?, ?, ?, ?, ?, applied_version, ?, ?, ?, ?, ?, work_session_id, session_sequence
                FROM configuration_state LEFT JOIN work_session ON work_session_id = ? WHERE applied_version = ?
                """, sequence, required(sample.recordId()), runId, position, sample.occurredAt().toString(),
                required(sample.definitionId()), sample.subsystemId(),
                sample.value() == null ? null : sample.value().toString(), required(sample.unit()),
                sample.quality(), session, sample.appliedVersion());
        if (inserted != 1) {
            throw new SQLException("Configuration missing or changed during generation");
        }
        return sequence;
    }

    List<Original> records(String runId) throws SQLException {
        return database.read(db -> query(db, "SELECT * FROM operational_record WHERE run_id = ? ORDER BY position",
                StationStorage::original, runId));
    }

    List<Original> pending(int limit) throws SQLException {
        if (limit < 1) {
            throw new IllegalArgumentException("Expected a positive batch size");
        }
        return database.read(db -> query(db, """
                SELECT * FROM operational_record WHERE delivery = 'PENDING' ORDER BY sequence LIMIT ?
                """, StationStorage::original, limit));
    }

    void requireRun(String runId) throws SQLException {
        if (database.read(db -> number(db, "SELECT count(*) FROM scenario_run WHERE run_id = ?", runId)) == 0) {
            throw new IllegalArgumentException("Unknown simulation run");
        }
    }

    List<Original> page(String runId, boolean replay, long after, long through, int limit) throws SQLException {
        return database.read(db -> query(db, """
                SELECT * FROM operational_record WHERE sequence > ? AND sequence <= ?
                  AND (? IS NULL OR run_id = ?)
                """ + (replay ? "" : " AND delivery = 'PENDING'") + " ORDER BY sequence LIMIT ?",
                StationStorage::original, after, through, runId, runId, limit));
    }

    List<Original> recentPending(long after, long through, int limit) throws SQLException {
        return database.read(db -> query(db, """
                SELECT * FROM operational_record WHERE delivery = 'PENDING' AND sequence > ? AND sequence <= ?
                ORDER BY sequence DESC LIMIT ?
                """, StationStorage::original, after, through, limit)).reversed();
    }

    static Original original(ResultSet row) throws SQLException {
        var value = row.getString("value");
        var sample = new Sample(row.getString("record_id"), Instant.parse(row.getString("occurred_at")),
                row.getString("applied_version"), row.getString("definition_id"), row.getString("subsystem_id"),
                value == null ? null : new BigDecimal(value), row.getString("unit"), row.getString("quality"));
        return new Original(row.getString("run_id"), row.getLong("position"), row.getLong("sequence"),
                sample, row.getString("delivery"), row.getString("work_session_id"), row.getLong("session_sequence"));
    }

    record Delivery(String recordId, String status, String storageClass, String reason) {
    }

    void recordDelivery(Delivery delivery) throws SQLException {
        recordDeliveries(List.of(delivery));
    }

    void recordDeliveries(List<Delivery> deliveries) throws SQLException {
        database.write(db -> {
            for (var delivery : deliveries) {
                update(db, "INSERT INTO delivery_result (record_id, status, storage_class, reason) VALUES (?, ?, ?, ?)",
                        delivery.recordId(), delivery.status(), delivery.storageClass(), delivery.reason());
                var state = switch (delivery.status()) {
                    case "ACCEPTED", "ALREADY_STORED" -> "CONFIRMED";
                    case "REJECTED" -> "REJECTED";
                    default -> null;
                };
                if (state != null) {
                    update(db, "UPDATE operational_record SET delivery = ? WHERE record_id = ? AND delivery <> 'CONFIRMED'",
                            state, delivery.recordId());
                }
            }
            return null;
        });
    }

    List<Delivery> deliveries(String recordId) throws SQLException {
        return database.read(db -> query(db, """
                SELECT status, storage_class, reason FROM delivery_result WHERE record_id = ? ORDER BY attempt
                """, row -> new Delivery(recordId, row.getString(1), row.getString(2), row.getString(3)), recordId));
    }
}
