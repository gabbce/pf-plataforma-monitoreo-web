package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.sql.SQLException;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "station.storage.sqlite-path")
final class ContinuousRecovery implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ContinuousRecovery.class);
    private final SimulationStore store;
    private final SimulationRunner runner;
    private Thread worker;

    ContinuousRecovery(StationStorage storage, StationConfiguration configuration) {
        store = storage.simulations();
        runner = new SimulationRunner(store, configuration, SimulationClock.SYSTEM);
    }

    @Override
    public void run(ApplicationArguments args) throws SQLException {
        store.active().filter(run -> run.mode() == SimulationStore.Mode.CONTINUOUS).ifPresent(run ->
                worker = Thread.ofVirtual().name("continuous-station").start(() -> {
                    try {
                        runner.execute(run.id());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } catch (IOException | SQLException | RuntimeException failure) {
                        LOG.error("Cannot resume continuous simulation {}", run.id(), failure);
                    }
                }));
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        if (worker != null) {
            worker.interrupt();
            worker.join();
        }
    }
}
