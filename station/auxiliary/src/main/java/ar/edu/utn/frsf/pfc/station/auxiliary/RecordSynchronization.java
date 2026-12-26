package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication
@ConditionalOnProperty(name = "station.records.enabled", havingValue = "true")
final class RecordSynchronization implements ApplicationRunner {

    private static final Logger LOG = LoggerFactory.getLogger(RecordSynchronization.class);
    private final StationStorage storage;
    private final Environment environment;
    private final RecordSender.Settings settings;
    private final Duration interval;
    private final Duration activityInterval;
    private volatile boolean stopping;
    private Thread worker;

    RecordSynchronization(StationStorage storage, Environment environment) {
        this.storage = storage;
        this.environment = environment;
        settings = RecordSender.Settings.from(environment);
        interval = environment.getProperty("station.records.interval", Duration.class, Duration.ofSeconds(5));
        activityInterval = environment.getProperty("station.sessions.activity-interval", Duration.class,
                Duration.ofMinutes(5));
        if (!interval.isPositive()) {
            throw new IllegalArgumentException("Expected positive Station synchronization interval");
        }
        if (settings.sessionsEnabled() && (!activityInterval.isPositive()
                || activityInterval.compareTo(Duration.ofHours(1)) >= 0)) {
            throw new IllegalArgumentException("Expected positive activity interval below one hour");
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        var platform = PlatformClient.from(environment);
        worker = Thread.ofVirtual().name("station-records").start(() -> {
            try (platform) {
                var client = new RecordsClient(platform);
                var activity = settings.sessionsEnabled() ? new ActivitySender(storage, platform) : null;
                if (activity != null) {
                    activity.start(activityInterval, interval);
                }
                try {
                    synchronize(new RecordSender(storage, (body, permit) -> {
                        if (stopping) {
                            throw new InterruptedException();
                        }
                        return client.post(body, null, permit);
                    }, settings, activity));
                } finally {
                    if (activity != null) {
                        activity.stop();
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void synchronize(RecordSender sender) throws InterruptedException {
        var backoff = settings.retryDelay();
        while (!stopping) {
            boolean failed = false;
            try {
                var result = sender.cycle();
                if (result.rejected() > 0 || result.unanswered() > 0) {
                    LOG.warn("Record synchronization: {}", result);
                } else if (result.confirmed() > 0) {
                    LOG.info("Record synchronization: {}", result);
                }
                failed = result.unanswered() > 0;
            } catch (DeliveryLock.Busy busy) {
                LOG.debug("Another sender owns the delivery lock");
            } catch (IOException | SQLException failure) {
                if (!stopping) {
                    LOG.warn("Record synchronization deferred: {}", failure.getMessage());
                }
                failed = true;
            }
            var delay = failed && backoff.compareTo(interval) > 0 ? backoff : interval;
            backoff = failed ? settings.increase(backoff) : settings.retryDelay();
            if (!stopping) {
                Thread.sleep(delay);
            }
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        stopping = true;
        if (worker != null) {
            worker.interrupt();
            worker.join();
        }
    }
}
