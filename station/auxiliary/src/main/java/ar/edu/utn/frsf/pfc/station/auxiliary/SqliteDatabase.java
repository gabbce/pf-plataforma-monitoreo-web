package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.sqlite.SQLiteConfig;

final class SqliteDatabase {

    private final Path file;
    private final String instance;
    private final String producer;
    private final int busyTimeout;

    SqliteDatabase(Path path, String instance, String producer) {
        this(path, instance, producer, 5000);
    }

    private SqliteDatabase(Path path, String instance, String producer, int busyTimeout) {
        this.busyTimeout = busyTimeout;
        this.file = path.toAbsolutePath().normalize();
        this.instance = required(instance);
        this.producer = required(producer);
    }

    SqliteDatabase withTimeout(Duration timeout) {
        return new SqliteDatabase(file, instance, producer, (int) Math.clamp(timeout.toMillis(), 0, busyTimeout));
    }

    static String required(String text) {
        if (text == null || text.isBlank() || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Expected a nonblank identifier");
        }
        return text;
    }

    void provision() throws SQLException, IOException {
        if (Files.exists(file) && Files.size(file) == 0) {
            throw new SQLException("Refusing to provision a truncated database");
        }
        transaction(true, true, db -> {
            if (number(db, "PRAGMA user_version") == 0 && number(db, "SELECT count(*) FROM sqlite_schema") == 0) {
                executeScript(db, "/station-schema.sql");
                update(db, "INSERT INTO station_identity (id, instance_id, producer_id) VALUES (1, ?, ?)",
                        instance, producer);
            }
            upgradeAndValidate(db);
            return null;
        });
    }

    private static void executeScript(Connection db, String resource) throws SQLException {
        try (var input = SqliteDatabase.class.getResourceAsStream(resource);
                var statement = db.createStatement()) {
            for (var sql : new String(input.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
        } catch (IOException failure) {
            throw new SQLException("Cannot read " + resource, failure);
        }
    }

    void recover() throws SQLException {
        write(db -> {
            upgradeAndValidate(db);
            return null;
        });
    }

    void check() throws SQLException {
        if (!Files.isWritable(file) || !Files.isWritable(file.getParent())) {
            throw new SQLException("Storage is not writable");
        }
        read(db -> null);
    }

    private void upgradeAndValidate(Connection db) throws SQLException {
        validate(db);
        if (number(db, "PRAGMA user_version") == 1) {
            // Old runs have no timing or lifecycle metadata. Leave their originals untouched.
            executeScript(db, "/station-simulation.sql");
        }
        if (number(db, "SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name = 'simulation'") != 1) {
            throw new SQLException("Missing simulation schema");
        }
        if (number(db, "PRAGMA user_version") == 2) {
            executeScript(db, "/station-sessions.sql");
            validate(db);
        }
        WorkSessions.validate(db);
    }

    private void validate(Connection db) throws SQLException {
        checkIdentity(db);
        if (!query(db, "PRAGMA quick_check", row -> row.getString(1)).equals(List.of("ok"))
                || !query(db, "PRAGMA foreign_key_check", row -> row.getString(1)).isEmpty()
                || number(db, """
                        SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name IN (
                            'station_identity', 'configuration_version', 'configuration_state', 'configuration_result',
                            'scenario_run', 'operational_record', 'delivery_result')
                        """) != 7
                || number(db, """
                        SELECT count(*) FROM configuration_state WHERE id = 1
                        AND applied_version IS (SELECT version FROM configuration_result
                                                WHERE result = 'APPLIED' ORDER BY decision DESC LIMIT 1)
                        """) != 1
                || number(db, "SELECT count(*) FROM operational_record") != number(db, "SELECT last_sequence FROM station_identity")
                || number(db, """
                        SELECT count(*) FROM scenario_run r
                        WHERE next_position <> (SELECT count(*) FROM operational_record WHERE run_id = r.run_id)
                           OR next_position <> (SELECT coalesce(max(position) + 1, 0)
                                                FROM operational_record WHERE run_id = r.run_id)
                        """) != 0
                || number(db, """
                        SELECT EXISTS (
                            SELECT 1 FROM operational_record r
                            WHERE delivery <> CASE
                                WHEN EXISTS (SELECT 1 FROM delivery_result d WHERE d.record_id = r.record_id
                                    AND status IN ('ACCEPTED', 'ALREADY_STORED')) THEN 'CONFIRMED'
                                WHEN EXISTS (SELECT 1 FROM delivery_result d WHERE d.record_id = r.record_id
                                    AND status = 'REJECTED') THEN 'REJECTED'
                                ELSE 'PENDING' END)
                        """) != 0) {
            throw new SQLException("Inconsistent Station storage");
        }
    }

    private void checkIdentity(Connection db) throws SQLException {
        long version = number(db, "PRAGMA user_version");
        if (version < 1 || version > 3 || number(db, """
                SELECT count(*) FROM station_identity
                WHERE id = 1 AND instance_id = ? AND producer_id = ?
                  AND last_sequence = (SELECT coalesce(max(sequence), 0) FROM operational_record)
                """, instance, producer) != 1) {
            throw new SQLException("Incompatible schema, Station identity or sequence");
        }
        if (version == 3 && number(db, """
                SELECT power_marker IS (SELECT power_marker FROM work_session ORDER BY session_sequence DESC LIMIT 1)
                FROM station_identity
                """) != 1) {
            throw new SQLException("Inconsistent power marker");
        }
    }

    <T> T write(Work<T> work) throws SQLException {
        return transaction(false, true, work);
    }

    <T> T read(Work<T> work) throws SQLException {
        return transaction(false, false, work);
    }

    private <T> T transaction(boolean create, boolean write, Work<T> work) throws SQLException {
        var mode = create ? "rwc" : write ? "rw" : "ro";
        var url = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=" + mode;
        var config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(busyTimeout);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        try (var db = DriverManager.getConnection(url, config.toProperties());
                var statement = db.createStatement()) {
            statement.execute(write ? "BEGIN IMMEDIATE" : "BEGIN");
            try {
                if (!create) {
                    checkIdentity(db);
                }
                var result = work.run(db);
                statement.execute("COMMIT");
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    statement.execute("ROLLBACK");
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }

    static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            bind(statement, args);
            return statement.executeUpdate();
        }
    }

    static long number(Connection db, String sql, Object... args) throws SQLException {
        return query(db, sql, row -> row.getLong(1), args).getFirst();
    }

    static <T> List<T> query(Connection db, String sql, Mapper<T> mapper, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            bind(statement, args);
            try (var rows = statement.executeQuery()) {
                var results = new ArrayList<T>();
                while (rows.next()) {
                    results.add(mapper.map(rows));
                }
                return results;
            }
        }
    }

    private static void bind(PreparedStatement statement, Object[] args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            statement.setObject(i + 1, args[i]);
        }
    }

    interface Work<T> {
        T run(Connection db) throws SQLException;
    }

    interface Mapper<T> {
        T map(ResultSet row) throws SQLException;
    }
}
