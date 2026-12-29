package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

final class PowerShutdown {

    private static final Logger LOG = LoggerFactory.getLogger(PowerShutdown.class);

    static void execute(StationStorage storage, Environment env, Instant at) throws Exception {
        execute(storage, env, at, System.nanoTime());
    }

    static void execute(StationStorage storage, Environment env, Instant at, long start) throws Exception {
        var budget = env.getProperty("station.sessions.shutdown-timeout", Duration.class, Duration.ofSeconds(5));
        if (!budget.isPositive()) {
            throw new IllegalArgumentException("Expected positive shutdown timeout");
        }
        long deadline = start + budget.toNanos();
        var saved = new AtomicBoolean();
        // Bound the caller even if a driver, token file or HTTP client does not respond to interruption.
        var task = new FutureTask<Void>(() -> {
            var current = storage.withTimeout(remaining(deadline)).sessions().current()
                    .filter(c -> "ON".equals(c.state())).orElseThrow(() -> new IllegalStateException("No open cycle"));
            var end = storage.withTimeout(remaining(deadline)).sessions().powerOff(current.id(), at);
            if (end == null) {
                throw new IllegalStateException("Cycle already closed");
            }
            saved.set(true);
            if (env.getProperty("station.sessions.enabled", Boolean.class, false)) {
                post(storage, env, deadline, end);
            } else {
                LOG.warn("Session end pending: v2 delivery disabled");
            }
            return null;
        });
        Thread.ofVirtual().name("station-power-off").start(task);
        try {
            task.get(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeout) {
            if (!saved.get()) {
                throw new TimeoutException("Shutdown deadline expired before local persistence was confirmed");
            }
            LOG.warn("Shutdown deadline expired without delivery confirmation");
        } catch (ExecutionException failure) {
            var cause = failure.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            if (!saved.get()) {
                throw new IllegalStateException("Cannot persist session end", cause);
            }
            var reason = cause instanceof ConnectException ? "cannot connect to platform" : cause.getMessage();
            LOG.warn("Session end pending: {}", reason == null || reason.isBlank() ? cause.getClass().getName() : reason);
        } finally {
            task.cancel(true);
        }
    }

    // The terminal record is independent of the ordinary delivery lock, backlog and retry policy.
    private static void post(StationStorage storage, Environment env, long deadline, StationStorage.Original end)
            throws Exception {
        var identity = storage.withTimeout(remaining(deadline)).identity();
        var body = RecordBatcher.body(RecordBatcher.split(identity, List.of(end), Integer.MAX_VALUE).getFirst());
        try (var platform = PlatformClient.from(env)) {
            var response = new RecordsClient(platform).post(body, remaining(deadline));
            var result = response.results().get(end.sample().recordId());
            if (result == null) {
                LOG.warn("Session end pending: no matching result (HTTP {})", response.status());
                return;
            }
            storage.withTimeout(remaining(deadline)).recordDelivery(result);
            if ("REJECTED".equals(result.status()) || "RETRY".equals(result.status())) {
                LOG.warn("Session end delivery: {} ({})", result.status(), result.reason());
            }
        }
    }

    private static Duration remaining(long deadline) throws TimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos < 1_000_000 || Thread.currentThread().isInterrupted()) {
            throw new TimeoutException("Shutdown deadline expired");
        }
        return Duration.ofNanos(nanos);
    }
}
