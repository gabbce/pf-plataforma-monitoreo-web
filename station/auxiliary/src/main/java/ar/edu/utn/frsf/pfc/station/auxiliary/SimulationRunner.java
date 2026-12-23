package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import ar.edu.utn.frsf.pfc.station.auxiliary.MeasurementProcessor.Signal;
import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.Mode;
import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.Run;
import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.State;

final class SimulationRunner {

    private final SimulationStore store;
    private final StationConfiguration configuration;
    private final SimulationClock clock;

    SimulationRunner(SimulationStore store, StationConfiguration configuration, SimulationClock clock) {
        this.store = store;
        this.configuration = configuration;
        this.clock = clock;
    }

    String start(ScenarioSource scenario, Instant base, Mode mode, Long seconds) throws SQLException, IOException {
        var version = configuration.requireCurrent().version();
        var now = clock.now();
        return store.start(base == null ? now : base, scenario, mode, seconds, now, version);
    }

    Run execute(String id) throws SQLException, IOException, InterruptedException {
        var run = store.get(id);
        if (run.state() != State.RUNNING) {
            return run;
        }
        try {
            var settings = configuration.requireCurrent();
            if (!settings.version().equals(run.version())) {
                throw new IOException("Run requires its original configuration");
            }
            var processor = new MeasurementProcessor(new ScenarioSource(run.scenario()), settings);
            boolean paced = run.mode() != Mode.ACCELERATED;
            long second = run.nextSecond();
            long rpm = run.rpmReads();
            long coolant = run.coolantReads();
            var samples = new ArrayList<StationStorage.Sample>(2);
            if (paced) {
                // On restart skip every elapsed slot, including the last uncommitted one.
                var elapsed = Duration.between(run.startedAt(), clock.now());
                if (second > 0 || elapsed.toSeconds() > 0) {
                    second = Math.max(second, elapsed.getSeconds() + (elapsed.getNano() > 0 ? 1 : 0));
                }
            }
            while (run.duration() == null || second < run.duration()) {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                if (paced) {
                    clock.await(run.startedAt().plusSeconds(second));
                    second = Math.max(second, Duration.between(run.startedAt(), clock.now()).getSeconds());
                    if (run.duration() != null && second >= run.duration()) {
                        break;
                    }
                }
                var occurrence = run.base().plusSeconds(second);
                for (var signal : Signal.values()) {
                    if (processor.process(signal, second, (selected, reading) ->
                            samples.add(new StationStorage.Sample(UUID.randomUUID().toString(), occurrence,
                                    settings.version(), selected.definition, "engine", reading.value(),
                                    selected.unit, reading.quality().name())))) {
                        if (signal == Signal.RPM) {
                            rpm++;
                        } else {
                            coolant++;
                        }
                    }
                }
                second++;
                // Recompute at most a minute of deterministic, unrecorded reads after an interruption.
                if (paced || !samples.isEmpty() || second - run.nextSecond() >= 60
                        || run.duration() != null && second == run.duration()) {
                    if (!store.advance(run, second, rpm, coolant, samples)) {
                        return store.get(id);
                    }
                    run = new Run(id, run.base(), run.scenario(), run.mode(), run.duration(), run.startedAt(),
                            run.version(), State.RUNNING, second, run.records() + samples.size(), rpm, coolant);
                    samples.clear();
                }
            }
            if (paced) {
                clock.await(run.startedAt().plusSeconds(run.duration()));
            }
            store.finish(run, State.COMPLETED);
        } catch (SQLException | IOException | RuntimeException failure) {
            try {
                store.finish(run, State.FAILED);
            } catch (SQLException storageFailure) {
                failure.addSuppressed(storageFailure);
            }
            throw failure;
        }
        return store.get(id);
    }
}
