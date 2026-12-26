package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.number;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.query;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.update;

final class SimulationStore {

    enum Mode { ACCELERATED, REALTIME, CONTINUOUS }

    enum State { RUNNING, STOPPED, COMPLETED, FAILED }

    record Run(String id, Instant base, String scenario, Mode mode, Long duration, Instant startedAt,
            String version, State state, long nextSecond, long records, long rpmReads, long coolantReads) {
    }

    private final SqliteDatabase database;

    SimulationStore(SqliteDatabase database) {
        this.database = database;
    }

    String start(Instant base, ScenarioSource scenario, Mode mode, Long duration, Instant now, String version)
            throws SQLException {
        if ((mode == Mode.CONTINUOUS) != (duration == null) || duration != null && duration < 1) {
            throw new IllegalArgumentException("Expected positive duration only for bounded runs");
        }
        if (duration != null) {
            base.plusSeconds(duration);
        }
        var id = UUID.randomUUID().toString();
        return database.write(db -> {
            var cycle = WorkSessions.forAcquisition(db, base);
            update(db, "INSERT INTO scenario_run (run_id, base_time, scenario) VALUES (?, ?, ?)",
                    id, base.toString(), scenario.document());
            if (update(db, """
                    INSERT INTO simulation (run_id, mode, duration_seconds, started_at, state, version, work_session_id)
                    SELECT ?, ?, ?, ?, 'RUNNING', applied_version, ? FROM configuration_state WHERE applied_version = ?
                    """, id, mode.name(), duration, now.toString(), cycle, version) != 1) {
                throw new SQLException("Missing or changed configuration");
            }
            return id;
        });
    }

    Optional<Run> active() throws SQLException {
        return find(null);
    }

    Run get(String id) throws SQLException {
        return find(SqliteDatabase.required(id)).orElseThrow(() -> new SQLException("Unknown simulation"));
    }

    private Optional<Run> find(String id) throws SQLException {
        var filter = id == null ? "state = 'RUNNING'" : "run_id = ?";
        return database.read(db -> query(db, """
                SELECT run_id, base_time, scenario, mode, duration_seconds, started_at, version, state,
                       next_second, next_position, rpm_reads, coolant_reads
                FROM simulation JOIN scenario_run USING (run_id) WHERE
                """ + filter, row -> new Run(row.getString(1), Instant.parse(row.getString(2)), row.getString(3),
                Mode.valueOf(row.getString(4)), row.getObject(5) == null ? null : row.getLong(5),
                Instant.parse(row.getString(6)), row.getString(7), State.valueOf(row.getString(8)),
                row.getLong(9), row.getLong(10), row.getLong(11), row.getLong(12)),
                id == null ? new Object[0] : new Object[] {id}).stream().findFirst());
    }

    boolean advance(Run previous, long next, long rpm, long coolant, List<StationStorage.Sample> samples)
            throws SQLException {
        return database.write(db -> {
            if (update(db, """
                    UPDATE simulation SET next_second = ?, rpm_reads = ?, coolant_reads = ?
                    WHERE run_id = ? AND state = 'RUNNING' AND next_second = ?
                    """, next, rpm, coolant, previous.id(), previous.nextSecond()) != 1) {
                return false;
            }
            if (number(db, "SELECT count(*) FROM configuration_state WHERE applied_version = ?",
                    previous.version()) != 1) {
                throw new SQLException("Configuration changed during simulation");
            }
            long position = previous.records();
            for (var sample : samples) {
                StationStorage.append(db, previous.id(), position++, sample);
            }
            return true;
        });
    }

    void stop(String id) throws SQLException {
        database.write(db -> update(db, "UPDATE simulation SET state = 'STOPPED' WHERE run_id = ? AND state = 'RUNNING'",
                id));
    }

    void finish(Run run, State state) throws SQLException {
        database.write(db -> update(db, """
                UPDATE simulation SET state = ? WHERE run_id = ? AND state = 'RUNNING' AND next_second = ?
                """, state.name(), run.id(), run.nextSecond()));
    }
}
