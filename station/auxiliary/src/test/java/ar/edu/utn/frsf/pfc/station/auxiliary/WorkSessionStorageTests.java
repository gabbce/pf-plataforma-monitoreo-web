package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkSessionStorageTests {

    private static final Instant BASE = Instant.parse("2026-01-15T12:00:00Z");

    @TempDir
    Path directory;

    private Path file() {
        return directory.resolve("station.sqlite");
    }

    private StationStorage open() throws SQLException {
        return new StationStorage(file().toString(), "000123", "producer");
    }

    private StationStorage prepare() throws Exception {
        new SqliteDatabase(file(), "000123", "producer").provision();
        return open();
    }

    private static StationStorage.Sample rpm(String id, Instant at) {
        return new StationStorage.Sample(id, at, "v1", "engine.rpm", "engine", BigDecimal.TEN, "rpm", "VALID");
    }

    @Test
    void serializesPowerAndActivityAcrossConnections() throws Exception {
        var storage = prepare();
        var first = storage.sessions();
        var second = open().sessions();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> {
                start.await();
                return first.powerOn(BASE);
            });
            var b = executor.submit(() -> {
                start.await();
                return second.powerOn(BASE);
            });
            start.countDown();
            var cycle = a.get();
            assertThat(b.get()).isEqualTo(cycle);
            assertThat(open().sessions().current()).contains(cycle);
            assertThat(storage.pending(10)).hasSize(1);
            var event = storage.pending(1).getFirst();
            assertThat(event.event()).isTrue();
            assertThat(event.sample().appliedVersion()).isNull();
            assertThat(event.workSessionId()).isEqualTo(cycle.id());
            assertThat(first.reserveActivity()).isEmpty();
            storage.recordDelivery(new StationStorage.Delivery(event.sample().recordId(), "ALREADY_STORED",
                    "OPERATIONAL", null));
            var one = executor.submit(first::reserveActivity);
            var two = executor.submit(second::reserveActivity);
            assertThat(List.of(one.get().orElseThrow(), two.get().orElseThrow())).containsExactlyInAnyOrder(
                    new WorkSessions.Activity(cycle.id(), 1, 1), new WorkSessions.Activity(cycle.id(), 1, 2));
            assertThat(open().sessions().reserveActivity()).contains(new WorkSessions.Activity(cycle.id(), 1, 3));
            var off = executor.submit(() -> first.powerOff(BASE));
            var repeated = executor.submit(() -> second.powerOff(BASE));
            assertThat(off.get() == null).isNotEqualTo(repeated.get() == null);
            assertThat(first.reserveActivity()).isEmpty();
            assertThat(open().pending(10)).hasSize(1);
        }
    }

    @Test
    void missingPowerMarkerNeverFallsBackToLegacyMode() throws Exception {
        var storage = prepare();
        storage.sessions().powerOn(BASE);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file()); var sql = db.createStatement()) {
            sql.execute("UPDATE station_identity SET power_marker = NULL");
        }
        assertThatThrownBy(() -> storage.sessions().canTransmit()).isInstanceOf(SQLException.class);
        assertThatThrownBy(this::open).isInstanceOf(SQLException.class);
    }

    @Test
    void enforcesAcquisitionBoundariesAndNeverInventsEndOnCut() throws Exception {
        var storage = prepare();
        storage.decide(new StationStorage.Configuration("v1", "{}"), "initial", BASE, null);
        var simulations = storage.simulations();
        var sessions = storage.sessions();
        var scenario = ScenarioSource.load(null);
        var mode = SimulationStore.Mode.CONTINUOUS;
        var legacy = simulations.start(BASE, scenario, mode, null, BASE, "v1");
        assertThatThrownBy(() -> sessions.powerOn(BASE)).isInstanceOf(SQLException.class);
        simulations.stop(legacy);
        var first = sessions.powerOn(BASE);
        var start = storage.pending(1).getFirst();
        storage.recordDelivery(new StationStorage.Delivery(start.sample().recordId(), "ACCEPTED", "REVIEW", null));
        assertThat(sessions.reserveActivity()).isEmpty();
        assertThatThrownBy(() -> simulations.start(BASE.minusNanos(1), scenario, mode, null, BASE, "v1"))
                .isInstanceOf(SQLException.class);
        var run = simulations.start(BASE, scenario, mode, null, BASE, "v1");
        sessions.cut();
        assertThat(open().sessions().current().orElseThrow().state()).isEqualTo("CUT");
        assertThat(sessions.canTransmit()).isFalse();
        assertThat(simulations.active()).isEmpty();
        assertThatThrownBy(() -> simulations.start(BASE, scenario, mode, null, BASE, "v1"))
                .isInstanceOf(SQLException.class);
        var second = sessions.powerOn(BASE);
        assertThat(second.sequence()).isEqualTo(2);
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThatThrownBy(() -> sessions.powerOff(first.id(), BASE)).isInstanceOf(SQLException.class);
        assertThatThrownBy(() -> storage.append(run, 0, rpm("old", BASE))).isInstanceOf(SQLException.class);
        var next = simulations.start(BASE, scenario, mode, null, BASE, "v1");
        storage.append(next, 0, rpm("a", BASE));
        storage.append(next, 1, rpm("b", BASE.plusNanos(1)));
        assertThat(sessions.lastOccurrence()).isEqualTo(BASE.plusNanos(1));
        assertThatThrownBy(() -> sessions.powerOff(BASE)).isInstanceOf(SQLException.class);
        assertThat(simulations.active()).isPresent();
        var end = sessions.powerOff(BASE.plusNanos(1));
        assertThat(simulations.active()).isEmpty();
        assertThat(end.sample().definitionId()).isEqualTo("station.session.ended");
        assertThat(end.sequence()).isEqualTo(5);
        assertThat(open().pending(10)).extracting(StationStorage.Original::workSessionId)
                .containsExactly(second.id(), second.id(), second.id(), second.id());
    }

    @Test
    void rollsBackPowerTransitionOnEventFailureOrWriterContention() throws Exception {
        var storage = prepare();
        var cycle = storage.sessions().powerOn(BASE);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file()); var sql = db.createStatement()) {
            sql.execute("BEGIN IMMEDIATE");
            assertThatThrownBy(() -> storage.withTimeout(Duration.ofMillis(1)).sessions().powerOff(BASE))
                    .isInstanceOf(SQLException.class);
            sql.execute("ROLLBACK");
            sql.execute("""
                    CREATE TRIGGER fail_event BEFORE INSERT ON operational_record
                    BEGIN SELECT RAISE(ABORT, 'unable to persist event'); END
                    """);
            assertThatThrownBy(() -> storage.sessions().powerOff(BASE)).isInstanceOf(SQLException.class);
        }
        assertThat(open().sessions().current()).contains(cycle);
        assertThat(storage.identity().lastSequence()).isOne();
    }

    @Test
    void migratesV2PreservingOriginalsAndDeliveryHistoryEvenWhenTimesOverlap() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file()); var sql = db.createStatement()) {
            for (var script : List.of("/station-schema.sql", "/station-simulation.sql")) {
                try (var input = getClass().getResourceAsStream(script)) {
                    sql.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            sql.execute("INSERT INTO station_identity VALUES (1, '000123', 'producer', 2)");
            sql.execute("INSERT INTO configuration_version VALUES ('v1', '{}')");
            sql.execute("INSERT INTO scenario_run VALUES ('legacy', '2026-01-15T12:00:00Z', '{}', 2)");
            sql.execute("""
                    INSERT INTO operational_record VALUES
                    (1, 'a', 'legacy', 0, '2026-01-15T12:00:00Z', 'v1', 'engine.rpm', 'engine', '10', 'rpm', 'VALID', 'CONFIRMED'),
                    (2, 'b', 'legacy', 1, '2026-01-15T12:00:00Z', 'v1', 'engine.rpm', 'engine', '10', 'rpm', 'VALID', 'PENDING')
                    """);
            sql.execute("INSERT INTO delivery_result VALUES (1, 'a', 'ACCEPTED', 'OPERATIONAL', NULL)");
            sql.execute("INSERT INTO delivery_result VALUES (2, 'b', 'RETRY', NULL, 'later')");
        }
        var storage = open();
        assertThat(storage.sessions().current()).isEmpty();
        storage.sessions().powerOn(BASE);
        assertThat(open().records("legacy")).containsExactly(
                new StationStorage.Original("legacy", 0, 1, rpm("a", BASE), "CONFIRMED"),
                new StationStorage.Original("legacy", 1, 2, rpm("b", BASE), "PENDING"));
        assertThat(storage.pending(10)).extracting(StationStorage.Original::sequence).containsExactly(2L, 3L);
        assertThat(storage.deliveries("a")).containsExactly(new StationStorage.Delivery("a", "ACCEPTED", "OPERATIONAL", null));
        assertThat(storage.deliveries("b")).containsExactly(new StationStorage.Delivery("b", "RETRY", null, "later"));
    }
}
