package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Configuration;
import static ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Delivery;
import static ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Sample;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StationStorageTests {

    private static final Instant BASE = Instant.parse("2026-01-15T12:00:00.123456789Z");
    private static final Configuration FIRST = new Configuration("v1", "{\"interval\":60}");
    private static final Configuration SECOND = new Configuration("v2", "{\"interval\":30}");

    @TempDir
    Path directory;

    private Path file() {
        return directory.resolve("station.sqlite");
    }

    private static StationStorage open(Path path) throws SQLException {
        return new StationStorage(path.toString(), "000123", "producer");
    }

    private StationStorage prepare() throws Exception {
        new SqliteDatabase(file(), "000123", "producer").provision();
        var storage = open(file());
        storage.decide(FIRST, "initial", BASE, null);
        storage.start("run", BASE, "{\"scenario\":1}");
        return storage;
    }

    private static Sample rpm(String id) {
        return new Sample(id, BASE, "v1", "engine.rpm", "engine", new BigDecimal("1200.00"), "rpm", "VALID");
    }

    @Test
    void provisionsOnlyExplicitlyAndPreservesExistingIdentityAndSequence() throws Exception {
        assertThatThrownBy(() -> open(file())).isInstanceOf(SQLException.class);
        assertThat(file()).doesNotExist();
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file()); var sql = db.createStatement()) {
            sql.execute("VACUUM");
        }
        var storage = prepare();
        storage.append("run", 0, rpm("a"));
        new SqliteDatabase(file(), "000123", "producer").provision();
        assertThatThrownBy(() -> new SqliteDatabase(file(), "123", "producer").provision())
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> new StationStorage(file().toString(), "000123", "other"))
                .isInstanceOf(SQLException.class);
        assertThat(open(file()).identity()).isEqualTo(new StationStorage.Identity("000123", "producer", 1));
        var second = directory.resolve("second.sqlite");
        new SqliteDatabase(second, "000124", "another").provision();
        var isolated = new StationStorage(second.toString(), "000124", "another");
        assertThat(isolated.identity().lastSequence()).isZero();
        assertThat(isolated.pending(1)).isEmpty();
        assertThat(isolated.applied()).isEmpty();
        Files.delete(file());
        assertThatThrownBy(() -> storage.append("run", 1, rpm("b"))).isInstanceOf(SQLException.class);
        assertThat(file()).doesNotExist();
    }

    @Test
    void refusesEmptyTruncatedUnknownAndInconsistentStorage() throws Exception {
        var db = new SqliteDatabase(file(), "000123", "producer");
        Files.createFile(file());
        assertThatThrownBy(db::provision).isInstanceOf(SQLException.class);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file());
                var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE unrelated(id INTEGER)");
        }
        assertThatThrownBy(db::provision).isInstanceOf(SQLException.class);
        Files.delete(file());
        prepare();
        db.write(connection -> SqliteDatabase.update(connection, "UPDATE station_identity SET last_sequence = 42"));
        assertThatThrownBy(db::recover).isInstanceOf(SQLException.class);
        assertThatThrownBy(db::provision).isInstanceOf(SQLException.class);
    }

    @Test
    void detectsInconsistentPositionsConfigurationAndAcknowledgmentsOnReopen() throws Exception {
        var storage = prepare();
        storage.append("run", 0, rpm("a"));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file());
                var sql = connection.createStatement()) {
            sql.execute("UPDATE scenario_run SET next_position = 0");
            assertThatThrownBy(() -> open(file())).isInstanceOf(SQLException.class);
            sql.execute("UPDATE scenario_run SET next_position = 1");
            sql.execute("UPDATE configuration_state SET applied_version = NULL");
            assertThatThrownBy(() -> open(file())).isInstanceOf(SQLException.class);
            sql.execute("UPDATE configuration_state SET applied_version = 'v1'");
            sql.execute("UPDATE operational_record SET delivery = 'CONFIRMED'");
            assertThatThrownBy(() -> open(file())).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void firstRejectionDoesNotAuthorizeGeneration() throws Exception {
        new SqliteDatabase(file(), "000123", "producer").provision();
        var storage = open(file());
        storage.decide(FIRST, "rejected", null, "missing parameter");
        storage.start("run", BASE, "{}");
        assertThatThrownBy(() -> storage.append("run", 0, rpm("a"))).isInstanceOf(SQLException.class);
        assertThat(open(file()).identity().lastSequence()).isZero();
        assertThat(storage.reports(true).getFirst().appliedVersion()).isNull();
        assertThat(storage.applied()).isEmpty();
    }

    @Test
    void persistsApplicationWithItsReportAndRollsBackBothOnConflict() throws Exception {
        var storage = prepare();
        assertThatThrownBy(() -> storage.decide(SECOND, "initial", BASE, null)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.decide(new Configuration("v1", "{}"), "other", BASE, null))
                .isInstanceOf(SQLException.class);
        assertThat(open(file()).applied()).contains(FIRST);
        storage.confirmReport("initial");
        storage.decide(SECOND, "rejected", null, "out of range");
        var recovered = open(file());
        assertThat(recovered.applied()).contains(FIRST);
        assertThat(recovered.reports(true)).containsExactly(
                new StationStorage.Report("rejected", "v2", "REJECTED", "v1", "out of range", null, false));
        assertThat(recovered.reports(false)).hasSize(2);
        assertThat(recovered.reports(false).getFirst().reportedAt()).isEqualTo(BASE);
    }

    @Test
    void rollsBackSequenceAndRunPositionWhenTheOriginalCannotBeSaved() throws Exception {
        var storage = prepare();
        assertThat(storage.append("run", 0, rpm("a"))).isOne();
        assertThatThrownBy(() -> storage.append("run", 1, rpm("a"))).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.append("run", 0, rpm("b"))).isInstanceOf(SQLException.class);
        assertThat(open(file()).runs().getFirst().nextPosition()).isOne();
        assertThat(storage.append("run", 1, rpm("b"))).isEqualTo(2);
        storage.start("next", BASE, "{}");
        assertThat(storage.append("next", 0, rpm("c"))).isEqualTo(3);
        storage.decide(SECOND, "applied", BASE, null);
        assertThatThrownBy(() -> storage.append("next", 1, rpm("stale"))).isInstanceOf(SQLException.class);
        assertThat(open(file()).identity().lastSequence()).isEqualTo(3);
        assertThat(storage.records("run").getFirst().sample()).isEqualTo(rpm("a"));
    }

    @Test
    void preservesOriginalsAndDoesNotRegressConfirmedDeliveries() throws Exception {
        var storage = prepare();
        storage.append("run", 0, rpm("a"));
        storage.append("run", 1, rpm("b"));
        storage.append("run", 2, rpm("c"));
        var retry = new Delivery("a", "RETRY", null, "unavailable");
        storage.recordDelivery(retry);
        assertThat(storage.pending(1).getFirst().sample()).isEqualTo(rpm("a"));
        assertThatThrownBy(() -> storage.recordDelivery(new Delivery("a", "ACCEPTED", null, null)))
                .isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.recordDelivery(new Delivery("missing", "ACCEPTED", "REVIEW", null)))
                .isInstanceOf(SQLException.class);
        var accepted = new Delivery("a", "ACCEPTED", "OPERATIONAL", null);
        storage.recordDelivery(accepted);
        storage.recordDelivery(retry);
        storage.recordDelivery(new Delivery("b", "ALREADY_STORED", "REVIEW", null));
        storage.recordDelivery(new Delivery("c", "REJECTED", null, "conflict"));
        var recovered = open(file());
        assertThat(recovered.pending(5)).isEmpty();
        assertThat(recovered.records("run")).extracting(StationStorage.Original::delivery)
                .containsExactly("CONFIRMED", "CONFIRMED", "REJECTED");
        assertThat(recovered.deliveries("a")).containsExactly(retry, accepted, retry);
        assertThat(recovered.records("run").getFirst().sample()).isEqualTo(rpm("a"));
    }

    @Test
    void serializesIndependentWritersForTheSameProducer() throws Exception {
        var first = prepare();
        var second = open(file());
        second.start("second", BASE, "{}");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> {
                start.await();
                return first.append("run", 0, rpm("a"));
            });
            var b = executor.submit(() -> {
                start.await();
                return second.append("second", 0, rpm("b"));
            });
            start.countDown();
            assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(1L, 2L);
        }
        assertThat(open(file()).pending(10)).extracting(StationStorage.Original::sequence).containsExactly(1L, 2L);
    }

    @Test
    void resumesBetweenSamplesAfterCleanExitAndInterruptedWrite() throws Exception {
        prepare();
        child("save", 0);
        child("interrupt", 17);
        var recovered = open(file());
        assertThat(recovered.runs()).containsExactly(new StationStorage.Run("run", BASE, "{\"scenario\":1}", 1));
        assertThat(recovered.pending(10)).containsExactly(new StationStorage.Original("run", 0, 1, rpm("a"), "PENDING"));
        assertThat(recovered.reports(true)).hasSize(1);
        var coolant = new Sample("b", BASE, "v1", "engine.coolant_temperature", "engine",
                new BigDecimal("72.5"), "°C", "VALID");
        assertThat(recovered.append("run", 1, coolant)).isEqualTo(2);
        assertThat(open(file()).records("run")).extracting(StationStorage.Original::sample)
                .containsExactly(rpm("a"), coolant);
    }

    private void child(String action, int expected) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var process = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                StationStorageTests.class.getName(), action, file().toString()).inheritIO().start();
        try {
            assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(expected);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var path = Path.of(args[1]);
        if (args[0].equals("save")) {
            open(path).append("run", 0, rpm("a"));
        } else {
            new SqliteDatabase(path, "000123", "producer").write(db -> {
                SqliteDatabase.update(db, "UPDATE station_identity SET last_sequence = 2");
                SqliteDatabase.update(db, "UPDATE scenario_run SET next_position = 2");
                Runtime.getRuntime().halt(17);
                return null;
            });
        }
    }
}
