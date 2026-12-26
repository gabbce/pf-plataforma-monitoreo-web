package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.env.Environment;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;

import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.Mode;
import ar.edu.utn.frsf.pfc.station.auxiliary.SimulationStore.Run;

final class SimulationCommands {

    private SimulationCommands() {
    }

    static boolean matches(String[] args) {
        return args.length > 0 && Set.of("simulate", "resume-simulation", "stop-simulation", "simulation-status",
                        "power-on", "power-off", "power-cut", "power-status")
                .contains(args[0]);
    }

    static void execute(String[] args) throws Exception {
        if (args[0].startsWith("power-")) {
            var started = System.nanoTime();
            var env = new StandardEnvironment();
            env.setConversionService(new ApplicationConversionService());
            env.getPropertySources().addFirst(new SimpleCommandLinePropertySource(args));
            var path = env.getRequiredProperty("station.storage.sqlite-path");
            var instance = env.getRequiredProperty("station.instance-id");
            var producer = env.getRequiredProperty("station.producer-id");
            if ("power-off".equals(args[0])) {
                var storage = StationStorage.forShutdown(Path.of(path), instance, producer);
                PowerShutdown.execute(storage, env, occurrence(env), started);
            } else {
                power(args[0], new StationStorage(path, instance, producer), env);
            }
            return;
        }
        try (var context = new SpringApplicationBuilder(StationAuxiliaryApplication.class)
                .web(WebApplicationType.NONE).run(args)) {
            var env = context.getEnvironment();
            var storage = context.getBean(StationStorage.class);
            var store = storage.simulations();
            var runner = new SimulationRunner(store, context.getBean(StationConfiguration.class), SimulationClock.SYSTEM);
            if ("simulate".equals(args[0])) {
                if (env.getProperty("station.sessions.enabled", Boolean.class, false)
                        && storage.sessions().current().isEmpty()) {
                    throw new IllegalStateException("Start a power cycle with power-on before simulating");
                }
                var id = start(env, runner);
                System.out.println("runId=" + id);
                print(runner.execute(id));
                return;
            }
            var id = env.getProperty("simulation.id");
            var run = id != null ? store.get(id) : store.active().orElseThrow(
                    () -> new IllegalStateException("No running simulation. Specify --simulation.id to inspect a run"));
            switch (args[0]) {
                case "stop-simulation" -> {
                    store.stop(run.id());
                    print(store.get(run.id()));
                }
                case "resume-simulation" -> print(runner.execute(run.id()));
                default -> print(run);
            }
        }
    }

    static void power(String command, StationStorage storage, Environment env) throws Exception {
        var sessions = storage.sessions();
        switch (command) {
            case "power-on" -> {
                if (!env.getProperty("station.sessions.enabled", Boolean.class, false)) {
                    throw new IllegalStateException("Power cycles require station.sessions.enabled=true");
                }
                var at = occurrence(env);
                sessions.powerOn(at == null ? Instant.now() : at);
            }
            case "power-cut" -> sessions.cut();
            case "power-status" -> { }
            default -> throw new IllegalArgumentException("Unknown power command");
        }
        sessions.current().ifPresentOrElse(cycle -> System.out.printf(
                "power=%s workSessionId=%s sessionSequence=%d startedAt=%s endedAt=%s%n",
                cycle.state(), cycle.id(), cycle.sequence(), cycle.startedAt(), cycle.endedAt()),
                () -> System.out.println("power=NONE"));
    }

    private static Instant occurrence(Environment env) {
        var at = env.getProperty("simulation.at");
        if (at == null) {
            return null;
        }
        if (!at.endsWith("Z")) {
            throw new IllegalArgumentException("Expected UTC occurrence ending in Z");
        }
        return Instant.parse(at);
    }

    private static String start(Environment env, SimulationRunner runner) throws Exception {
        var mode = Mode.valueOf(env.getProperty("simulation.mode", "accelerated").toUpperCase(Locale.ROOT));
        var path = env.getProperty("simulation.scenario");
        var scenario = ScenarioSource.load(path == null ? null : Path.of(path));
        var base = env.getProperty("simulation.base");
        if (base != null && !base.endsWith("Z")) {
            throw new IllegalArgumentException("Expected UTC base ending in Z");
        }
        var duration = env.getProperty("simulation.duration");
        Long seconds = null;
        if (mode != Mode.CONTINUOUS) {
            var interval = duration == null ? Duration.ofHours(1) : Duration.parse(duration);
            if (!interval.isPositive() || interval.getNano() != 0) {
                throw new IllegalArgumentException("Expected a positive whole number of seconds");
            }
            seconds = interval.getSeconds();
        } else if (duration != null) {
            throw new IllegalArgumentException("Continuous runs have no duration");
        }
        return runner.start(scenario, base == null ? null : Instant.parse(base), mode, seconds);
    }

    private static void print(Run run) {
        System.out.printf("runId=%s state=%s mode=%s nextSecond=%d rpmReads=%d coolantReads=%d records=%d%n",
                run.id(), run.state(), run.mode(), run.nextSecond(), run.rpmReads(), run.coolantReads(), run.records());
    }
}
