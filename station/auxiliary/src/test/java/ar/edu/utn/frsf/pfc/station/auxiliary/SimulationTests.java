package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.Mode;
import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SimulationTests {

    private static final Instant BASE = Instant.parse("2026-01-15T12:00:00Z");
    private static final String DOCUMENT = StationConfigurationTests.OFFER;

    @TempDir
    Path directory;
    private Path file;
    private StationStorage storage;
    private SimulationStore store;
    private SimulationRunner runner;
    private ScenarioSource scenario;
    private final ManualClock clock = new ManualClock();

    private static StationStorage open(Path file) throws SQLException {
        return new StationStorage(file.toString(), "000123", "station-01");
    }

    @BeforeEach
    void prepare() throws Exception {
        file = directory.resolve("station.sqlite");
        new SqliteDatabase(file, "000123", "station-01").provision();
        storage = open(file);
        storage.decide(new StationStorage.Configuration("v1", DOCUMENT), "initial", BASE, null);
        scenario = ScenarioSource.load(null);
        restart();
    }

    private void restart() throws SQLException {
        storage = open(file);
        store = storage.simulations();
        runner = new SimulationRunner(store, new StationConfiguration(storage), clock);
    }

    @Test
    void comparesEveryMinuteAgainstIndependentExpectedValues() throws Exception {
        var id = runner.start(scenario, BASE, Mode.ACCELERATED, 3600L);
        var run = runner.execute(id);
        assertThat(run.state()).isEqualTo(State.COMPLETED);
        assertThat(run.rpmReads()).isEqualTo(3600);
        assertThat(run.coolantReads()).isEqualTo(1800);
        assertThat(clock.now()).isEqualTo(BASE);
        var records = storage.records(id);
        assertThat(records).hasSize(120);
        for (int minute = 0; minute < 60; minute++) {
            int rpm = minute < 5 ? minute * 200 : minute < 15 ? 1000 + 50 * (minute - 5)
                    : minute < 40 ? 1500 + 20 * (minute - 15) : minute < 50 ? 2000 - 120 * (minute - 40) : 0;
            double coolant = minute < 15 ? 20 + 3 * minute : minute < 40 ? 65 + 0.8 * (minute - 15)
                    : minute < 50 ? 85 - 0.5 * (minute - 40) : 80 - 6 * (minute - 50);
            var occurred = BASE.plusSeconds(minute * 60L);
            verify(records.get(2 * minute), occurred, "engine.rpm", "rpm", rpm);
            verify(records.get(2 * minute + 1), occurred, "engine.coolant_temperature", "°C", coolant);
        }
        assertThat(storage.pending(120)).isEqualTo(records);
        assertThat(runner.execute(id)).isEqualTo(run);
        var second = runner.start(scenario, BASE, Mode.ACCELERATED, 3600L);
        runner.execute(second);
        assertThat(second).isNotEqualTo(id);
        var repeated = storage.records(second);
        assertThat(repeated.getFirst().sequence()).isEqualTo(121);
        for (int i = 0; i < 120; i++) {
            var sample = repeated.get(i).sample();
            assertThat(sample.recordId()).isNotEqualTo(records.get(i).sample().recordId());
            assertThat(sample).usingRecursiveComparison().ignoringFields("recordId").isEqualTo(records.get(i).sample());
        }
    }

    private void verify(StationStorage.Original record, Instant occurred, String key, String unit, double value) {
        var sample = record.sample();
        assertThat(sample.occurredAt()).isEqualTo(occurred);
        assertThat(sample.definitionId()).isEqualTo(key);
        assertThat(sample.unit()).isEqualTo(unit);
        assertThat(sample.value()).isEqualByComparingTo(BigDecimal.valueOf(value));
        assertThat(sample.quality()).isEqualTo("VALID");
        assertThat(sample.appliedVersion()).isEqualTo("v1");
        assertThat(record.delivery()).isEqualTo("PENDING");
        assertThat(record.sequence()).isEqualTo(record.position() + 1);
    }

    @ParameterizedTest
    @ValueSource(longs = {10, 480, 1440, 4320})
    void acceleratesBoundedScenariosWithoutWallTimeWaits(long minutes) throws Exception {
        var id = runner.start(scenario, BASE, Mode.ACCELERATED, minutes * 60);
        var run = runner.execute(id);
        assertThat(run.records()).isEqualTo(minutes * 2);
        assertThat(run.rpmReads()).isEqualTo(minutes * 60);
        assertThat(run.coolantReads()).isEqualTo(minutes * 30);
        assertThat(storage.identity().lastSequence()).isEqualTo(minutes * 2);
        assertThat(clock.now()).isEqualTo(BASE);
        assertThat(open(file).simulations().get(id)).isEqualTo(run);
        if (minutes == 4320) {
            var sizes = new java.util.ArrayList<Integer>();
            var sender = new RecordSender(open(file), body -> {
                assertThat(body.length).isLessThanOrEqualTo(65536);
                var response = RecordSenderTests.accepted(body);
                sizes.add(response.results().size());
                return response;
            }, new RecordSender.Settings(100, 65536, 1, Duration.ofSeconds(1)));
            assertThat(sender.send(id, false).confirmed()).isEqualTo(8640);
            assertThat(sizes).hasSize(87).allMatch(size -> size <= 100);
            assertThat(storage.pending(1)).isEmpty();
        }
    }

    @Test
    void preservesQualityAndUsesRealReadingTimesForUnevenIntervals() throws Exception {
        var custom = new ScenarioSource("""
                {"stages":[{"name":"fault","seconds":5,"rpm":"INVALID","coolant":"MISSING"},
                           {"name":"recovery","seconds":7,"rpm":[0,0],"coolant":[30,30]}]}
                """);
        var document = DOCUMENT.replace("v1", "v2").replace("\"value\":60", "\"value\":5");
        storage.decide(new StationStorage.Configuration("v2", document), "update", BASE, null);
        var id = runner.start(custom, BASE, Mode.ACCELERATED, 12L);
        var run = runner.execute(id);
        assertThat(run.coolantReads()).isEqualTo(6);
        var samples = storage.records(id).stream().map(StationStorage.Original::sample).toList();
        assertThat(samples).extracting(StationStorage.Sample::occurredAt)
                .containsExactly(BASE, BASE, BASE.plusSeconds(5), BASE.plusSeconds(6),
                        BASE.plusSeconds(10), BASE.plusSeconds(10));
        assertThat(samples.get(0).quality()).isEqualTo("INVALID");
        assertThat(samples.get(1).quality()).isEqualTo("MISSING");
        assertThat(samples.get(0).value()).isNull();
        assertThat(samples.get(1).value()).isNull();
        assertThat(samples.get(2).value()).isZero();
        assertThat(samples).allMatch(sample -> sample.appliedVersion().equals("v2"));
    }

    @Test
    void realtimeUsesTheClockAndExcludesTheEndInstant() throws Exception {
        var id = runner.start(scenario, BASE, Mode.REALTIME, 60L);
        var run = runner.execute(id);
        assertThat(clock.now()).isEqualTo(BASE.plusSeconds(60));
        assertThat(run.records()).isEqualTo(2);
        assertThat(run.rpmReads()).isEqualTo(60);
        assertThat(run.coolantReads()).isEqualTo(30);
        assertThat(run.state()).isEqualTo(State.COMPLETED);
    }

    @Test
    void continuousRestartSkipsDowntimeRetainsPhaseAndHonorsExplicitStop() throws Exception {
        var id = runner.start(scenario, BASE, Mode.CONTINUOUS, null);
        assertThatThrownBy(() -> runner.start(scenario, BASE, Mode.CONTINUOUS, null))
                .isInstanceOf(SQLException.class);
        clock.interruptAt = BASE.plusSeconds(3);
        assertThatThrownBy(() -> runner.execute(id)).isInstanceOf(InterruptedException.class);
        assertThat(store.active().orElseThrow().records()).isEqualTo(2);
        clock.now = BASE.plusSeconds(119);
        clock.interruptAt = BASE.plusSeconds(121);
        restart();
        assertThatThrownBy(() -> runner.execute(id)).isInstanceOf(InterruptedException.class);
        var run = store.get(id);
        assertThat(run.rpmReads()).isEqualTo(5);
        assertThat(run.coolantReads()).isEqualTo(3);
        assertThat(storage.records(id)).extracting(row -> row.sample().occurredAt())
                .containsExactly(BASE, BASE, BASE.plusSeconds(120), BASE.plusSeconds(120));
        store.stop(id);
        restart();
        assertThat(store.active()).isEmpty();
        assertThat(runner.execute(id).state()).isEqualTo(State.STOPPED);
        assertThat(storage.identity().lastSequence()).isEqualTo(4);
    }

    @Test
    void rollsBackBothInsertsOnProcessLossAndResumesExactlyOnce() throws Exception {
        var id = runner.start(scenario, BASE, Mode.ACCELERATED, 60L);
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var child = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
                SimulationTests.class.getName(), file.toString()).inheritIO().start();
        try {
            assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isEqualTo(17);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly().waitFor();
            }
        }
        restart();
        assertThat(storage.identity().lastSequence()).isZero();
        assertThat(storage.records(id)).isEmpty();
        assertThat(store.get(id).nextSecond()).isZero();
        assertThat(runner.execute(id).records()).isEqualTo(2);
        assertThat(storage.records(id)).extracting(StationStorage.Original::sequence).containsExactly(1L, 2L);
    }

    public static void main(String[] args) throws Exception {
        var store = open(Path.of(args[0])).simulations();
        var run = store.active().orElseThrow();
        store.advance(run, 1, 1, 1, new AbstractList<>() {
            @Override
            public StationStorage.Sample get(int index) {
                if (index == 1) {
                    Runtime.getRuntime().halt(17);
                }
                return new StationStorage.Sample("uncommitted", BASE, "v1", "engine.rpm", "engine",
                        BigDecimal.ZERO, "rpm", "VALID");
            }

            @Override
            public int size() {
                return 2;
            }
        });
    }

    @Test
    void upgradesV1WithoutReinterpretingOldRuns() throws Exception {
        storage.start("legacy", BASE, "{}");
        storage.append("legacy", 0, new StationStorage.Sample("existing", BASE, "v1", "engine.rpm",
                "engine", BigDecimal.TEN, "rpm", "VALID"));
        var original = storage.records("legacy");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("DROP TABLE simulation");
            sql.execute("PRAGMA user_version = 1");
        }
        restart();
        assertThat(store.active()).isEmpty();
        assertThat(storage.records("legacy")).isEqualTo(original);
        assertThat(storage.reports(true)).hasSize(1);
        var run = runner.execute(runner.start(scenario, BASE, Mode.ACCELERATED, 1L));
        assertThat(storage.records(run.id()).getFirst().sequence()).isEqualTo(2);
    }

    @Test
    void neverMixesVersionsOrGeneratesWithoutConfiguration() throws Exception {
        var id = runner.start(scenario, BASE, Mode.ACCELERATED, 60L);
        storage.decide(new StationStorage.Configuration("v2", DOCUMENT.replace("v1", "v2")), "changed", BASE, null);
        assertThatThrownBy(() -> runner.execute(id)).isInstanceOf(IOException.class);
        assertThat(store.get(id).state()).isEqualTo(State.FAILED);
        assertThat(storage.records(id)).isEmpty();
        var empty = directory.resolve("unconfigured.sqlite");
        new SqliteDatabase(empty, "000123", "station-01").provision();
        var other = open(empty);
        var unprepared = new SimulationRunner(other.simulations(), new StationConfiguration(other), clock);
        assertThatThrownBy(() -> unprepared.start(scenario, BASE, Mode.ACCELERATED, 60L))
                .isInstanceOf(IOException.class);
        assertThat(other.runs()).isEmpty();
    }

    @Test
    void rejectsMalformedStagesBeforeStarting() {
        for (var json : List.of("{}", "{\"stages\":[]}", scenario.document().replace("\"seconds\":300", "\"seconds\":0"),
                scenario.document().replace("\"rpm\":[0,1000]", "\"rpm\":false"))) {
            assertThatThrownBy(() -> new ScenarioSource(json)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static final class ManualClock implements SimulationClock {
        Instant now = BASE;
        Instant interruptAt = Instant.MAX;

        @Override
        public Instant now() {
            return now;
        }

        @Override
        public void await(Instant target) throws InterruptedException {
            if (!target.isBefore(interruptAt)) {
                throw new InterruptedException();
            }
            if (target.isBefore(now)) {
                throw new AssertionError("Cannot move the clock backwards");
            }
            now = target;
        }
    }
}
