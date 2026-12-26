package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.number;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.query;
import static ar.edu.utn.frsf.pfc.station.auxiliary.SqliteDatabase.update;

final class WorkSessions {

    record Cycle(String id, long sequence, Instant startedAt, Instant endedAt, String state) {
    }

    record Activity(String workSessionId, long sessionSequence, long activitySequence) {
    }

    private final SqliteDatabase database;

    WorkSessions(SqliteDatabase database) {
        this.database = database;
    }

    static void validate(Connection db) throws SQLException {
        if (number(db, "SELECT count(*) = coalesce(max(session_sequence), 0) FROM work_session") != 1
                || number(db, """
                        SELECT EXISTS (
                            SELECT 1 FROM work_session w
                            LEFT JOIN operational_record s ON s.work_session_id = w.work_session_id
                                AND s.run_id IS NULL AND s.definition_id = 'station.session.started'
                            LEFT JOIN operational_record e ON e.work_session_id = w.work_session_id
                                AND e.run_id IS NULL AND e.definition_id = 'station.session.ended'
                            WHERE w.started_at IS NOT s.occurred_at OR w.ended_at IS NOT e.occurred_at
                               OR length(trim(power_marker)) = 0 OR activity_sequence < 0
                               OR (state = 'ON' AND w.session_sequence <> (SELECT max(session_sequence) FROM work_session)))
                        """) != 0
                || number(db, """
                        SELECT EXISTS (
                            SELECT 1 FROM operational_record r LEFT JOIN simulation s USING (run_id)
                            WHERE r.run_id IS NOT NULL AND r.work_session_id IS NOT s.work_session_id)
                        """) != 0
                || number(db, """
                        SELECT EXISTS (
                            SELECT 1 FROM simulation WHERE state = 'RUNNING' AND EXISTS (SELECT 1 FROM work_session)
                              AND NOT EXISTS (SELECT 1 FROM work_session w
                                              WHERE w.work_session_id = simulation.work_session_id AND w.state = 'ON'))
                        """) != 0) {
            throw new SQLException("Inconsistent work sessions");
        }
    }

    Optional<Cycle> current() throws SQLException {
        return database.read(WorkSessions::current);
    }

    private static Optional<Cycle> current(Connection db) throws SQLException {
        return query(db, """
                SELECT work_session_id, session_sequence, started_at, ended_at, state
                FROM work_session JOIN station_identity USING (power_marker)
                """, row -> new Cycle(row.getString(1), row.getLong(2), Instant.parse(row.getString(3)),
                row.getString(4) == null ? null : Instant.parse(row.getString(4)), row.getString(5)))
                .stream().findFirst();
    }

    boolean canTransmit() throws SQLException {
        return current().map(cycle -> cycle.state().equals("ON")).orElse(true);
    }

    // Only the asynchronous dispatch is serialized with power transitions.
    // The HTTP response is awaited after releasing SQLite's writer lock.
    record Permit(WorkSessions sessions, String cycleId) {
        void check(Connection db) throws SQLException {
            var cycle = current(db);
            if (cycle.isEmpty() ? cycleId != null
                    : !cycle.get().state().equals("ON") || !cycle.get().id().equals(cycleId)) {
                throw new SQLException("Station switched off or changed power cycle");
            }
        }

        <T> T dispatch(Supplier<T> start) throws SQLException {
            return sessions.database.write(db -> {
                check(db);
                return start.get();
            });
        }
    }

    Permit permit() throws SQLException {
        return new Permit(this, current().map(Cycle::id).orElse(null));
    }

    static String forAcquisition(Connection db, Instant base) throws SQLException {
        var cycle = current(db).orElse(null);
        if (cycle == null) {
            return null;
        }
        if (!cycle.state().equals("ON") || base.isBefore(cycle.startedAt())) {
            throw new SQLException("Acquisition outside powered session");
        }
        return cycle.id();
    }

    Cycle powerOn(Instant at) throws SQLException {
        return database.write(db -> {
            var previous = current(db);
            if (previous.isPresent() && previous.get().state().equals("ON")) {
                return previous.get();
            }
            if (number(db, "SELECT count(*) FROM simulation WHERE state = 'RUNNING'") != 0) {
                throw new SQLException("Stop legacy acquisition before powering on");
            }
            var cycle = new Cycle(UUID.randomUUID().toString(), previous.map(Cycle::sequence).orElse(0L) + 1,
                    at, null, "ON");
            var marker = UUID.randomUUID().toString();
            update(db, """
                    INSERT INTO work_session (session_sequence, work_session_id, power_marker, started_at, state)
                    VALUES (?, ?, ?, ?, 'ON')
                    """, cycle.sequence(), cycle.id(), marker, at.toString());
            update(db, "UPDATE station_identity SET power_marker = ?", marker);
            event(db, cycle, "station.session.started", at);
            return cycle;
        });
    }

    Instant lastOccurrence() throws SQLException {
        return database.read(db -> lastOccurrence(db, current(db).orElseThrow(() -> new SQLException("No session"))));
    }

    private static Instant lastOccurrence(Connection db, Cycle cycle) throws SQLException {
        // Remove Z so whole seconds sort before fractions of the same UTC second.
        return query(db, """
                SELECT occurred_at FROM operational_record WHERE work_session_id = ? AND run_id IS NOT NULL
                ORDER BY rtrim(occurred_at, 'Z') DESC LIMIT 1
                """, row -> Instant.parse(row.getString(1)), cycle.id()).stream().findFirst().orElse(cycle.startedAt());
    }

    StationStorage.Original powerOff(Instant at) throws SQLException {
        return powerOff(null, at);
    }

    StationStorage.Original powerOff(String expectedId, Instant at) throws SQLException {
        return database.write(db -> {
            var cycle = current(db).orElseThrow(() -> new SQLException("No powered session"));
            if (expectedId != null && !expectedId.equals(cycle.id())) {
                throw new SQLException("Power cycle changed");
            }
            if (!cycle.state().equals("ON")) {
                return null;
            }
            var latest = lastOccurrence(db, cycle);
            var end = at == null ? Instant.now() : at;
            if (end.isBefore(latest)) {
                if (at != null) {
                    throw new SQLException("Session end precedes start or measurements");
                }
                end = latest;
            }
            stop(db, "OFF", end);
            return event(db, cycle, "station.session.ended", end);
        });
    }

    void cut() throws SQLException {
        database.write(db -> {
            stop(db, "CUT", null);
            return null;
        });
    }

    private static void stop(Connection db, String state, Instant at) throws SQLException {
        if (update(db, "UPDATE work_session SET state = ?, ended_at = ? WHERE state = 'ON'",
                state, at == null ? null : at.toString()) != 1) {
            throw new SQLException("No powered session");
        }
        update(db, "UPDATE simulation SET state = 'STOPPED' WHERE state = 'RUNNING'");
    }

    private static StationStorage.Original event(Connection db, Cycle cycle, String definition, Instant at)
            throws SQLException {
        var sequence = StationStorage.nextSequence(db);
        update(db, """
                INSERT INTO operational_record (sequence, record_id, occurred_at, definition_id,
                    work_session_id, session_sequence) VALUES (?, ?, ?, ?, ?, ?)
                """, sequence, UUID.randomUUID().toString(), at.toString(), definition, cycle.id(), cycle.sequence());
        return query(db, "SELECT * FROM operational_record WHERE sequence = ?", StationStorage::original, sequence)
                .getFirst();
    }

    Optional<Activity> reserveActivity() throws SQLException {
        return database.write(db -> query(db, """
                UPDATE work_session SET activity_sequence = activity_sequence + 1
                WHERE state = 'ON' AND EXISTS (
                    SELECT 1 FROM operational_record r JOIN delivery_result d USING (record_id)
                    WHERE r.work_session_id = work_session.work_session_id AND r.run_id IS NULL
                      AND r.definition_id = 'station.session.started' AND r.delivery = 'CONFIRMED'
                      AND d.storage_class = 'OPERATIONAL')
                RETURNING work_session_id, session_sequence, activity_sequence
                """, row -> new Activity(row.getString(1), row.getLong(2), row.getLong(3))).stream().findFirst());
    }
}
