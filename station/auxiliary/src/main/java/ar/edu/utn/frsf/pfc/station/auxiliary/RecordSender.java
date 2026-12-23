package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import ar.edu.utn.frsf.pfc.station.auxiliary.RecordBatcher.Item;
import ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Delivery;

final class RecordSender {

    @FunctionalInterface
    interface Transport {
        RecordsClient.Response post(byte[] body) throws IOException, InterruptedException;
    }

    record Settings(int maxRecords, int maxBytes, int attempts, Duration retryDelay, Duration maxRetryDelay) {
        Settings(int maxRecords, int maxBytes, int attempts, Duration retryDelay) {
            this(maxRecords, maxBytes, attempts, retryDelay, Duration.ofSeconds(30));
        }

        Settings {
            if (maxRecords < 1 || maxBytes < 1 || attempts < 1 || attempts > 10
                    || !retryDelay.isPositive() || retryDelay.compareTo(maxRetryDelay) > 0) {
                throw new IllegalArgumentException("Invalid record delivery limits");
            }
        }

        static Settings from(Environment env) {
            return new Settings(env.getProperty("station.records.max-records", Integer.class, 100),
                    env.getProperty("station.records.max-bytes", Integer.class, 65536),
                    env.getProperty("station.records.attempts", Integer.class, 3),
                    env.getProperty("station.records.retry-delay", Duration.class, Duration.ofSeconds(1)),
                    env.getProperty("station.records.max-retry-delay", Duration.class, Duration.ofSeconds(30)));
        }

        Duration increase(Duration delay) {
            return delay.compareTo(maxRetryDelay.dividedBy(2)) >= 0 ? maxRetryDelay : delay.multipliedBy(2);
        }
    }

    private final StationStorage storage;
    private final Transport transport;
    private final Settings settings;
    private long cursor;
    private long through;
    private long lastObserved;

    RecordSender(StationStorage storage, Transport transport, Settings settings) {
        this.storage = storage;
        this.transport = transport;
        this.settings = settings;
    }

    record Summary(long confirmed, long rejected, long unanswered) {
        Summary plus(Summary other) {
            return new Summary(confirmed + other.confirmed, rejected + other.rejected, unanswered + other.unanswered);
        }
    }

    Summary send(String runId, boolean replay) throws SQLException, IOException, InterruptedException {
        try (var lock = DeliveryLock.acquire(storage.path())) {
            return sendAll(runId, replay);
        }
    }

    // Sweep a fixed range so new arrivals cannot keep an old RETRY out of the next pass.
    // A second, disjoint selection gives new data a turn even during a long recovery.
    Summary cycle() throws SQLException, IOException, InterruptedException {
        try (var lock = DeliveryLock.acquire(storage.path())) {
            var identity = storage.identity();
            long latest = identity.lastSequence();
            if (cursor >= through) {
                cursor = 0;
                through = lastObserved == 0 ? latest : lastObserved;
            }
            var page = storage.page(null, false, cursor, through, settings.maxRecords());
            var recent = storage.recentPending(Math.max(through, lastObserved), latest, settings.maxRecords());
            lastObserved = latest;
            cursor = page.size() < settings.maxRecords() ? through : page.getLast().sequence();
            var total = new Summary(0, 0, 0);
            for (var selection : List.of(recent, page)) {
                for (var batch : RecordBatcher.split(identity, selection, settings.maxBytes())) {
                    total = total.plus(deliver(batch, true));
                }
            }
            return total;
        }
    }

    private Summary sendAll(String runId, boolean replay) throws SQLException, IOException, InterruptedException {
        if (runId != null) {
            storage.requireRun(runId);
        } else if (replay) {
            throw new IllegalArgumentException("Specify --simulation.id for resend-run");
        }
        var identity = storage.identity();
        long cursor = 0;
        var total = new Summary(0, 0, 0);
        while (cursor < identity.lastSequence()) {
            var page = storage.page(runId, replay, cursor, identity.lastSequence(), settings.maxRecords());
            if (page.isEmpty()) {
                break;
            }
            for (var batch : RecordBatcher.split(identity, page, settings.maxBytes())) {
                total = total.plus(deliver(batch, false));
            }
            cursor = page.getLast().sequence();
        }
        return total;
    }

    private Summary deliver(List<Item> batch, boolean automatic) throws SQLException, IOException, InterruptedException {
        long confirmed = 0;
        long rejected = 0;
        var delay = settings.retryDelay();
        for (int attempt = 1; attempt <= settings.attempts(); attempt++) {
            if (attempt > 1) {
                Thread.sleep(delay);
                delay = settings.increase(delay);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            var body = RecordBatcher.body(batch);
            if (body.length > settings.maxBytes()) {
                return oversized(batch.getFirst(), automatic);
            }
            RecordsClient.Response response;
            try {
                response = transport.post(body);
            } catch (IOException failure) {
                if (attempt == settings.attempts()) {
                    throw failure;
                }
                continue;
            }
            int status = response.status();
            if (status == 413) {
                if (batch.size() == 1) {
                    return oversized(batch.getFirst(), automatic);
                }
                int middle = batch.size() / 2;
                return new Summary(confirmed, rejected, 0).plus(deliver(batch.subList(0, middle), automatic))
                        .plus(deliver(batch.subList(middle, batch.size()), automatic));
            }
            if (status != 200) {
                if (attempt < settings.attempts() && (status == 429 || status >= 500)) {
                    continue;
                }
                throw new IOException("Record delivery failed: HTTP " + status);
            }
            var deliveries = new ArrayList<Delivery>();
            var remaining = new ArrayList<Item>();
            for (var item : batch) {
                var result = response.results().get(item.id());
                if (result != null) {
                    deliveries.add(result);
                }
                if (result == null || result.status().equals("RETRY")) {
                    remaining.add(item);
                } else if (result.status().equals("REJECTED")) {
                    rejected++;
                } else {
                    confirmed++;
                }
            }
            if (!deliveries.isEmpty()) {
                storage.recordDeliveries(deliveries);
            }
            batch = remaining;
            if (batch.isEmpty()) {
                break;
            }
        }
        return new Summary(confirmed, rejected, batch.size());
    }

    private static Summary oversized(Item item, boolean automatic) throws IOException {
        if (automatic) {
            LoggerFactory.getLogger(RecordSender.class).warn("Record exceeds request limit (413): {}", item.id());
            return new Summary(0, 0, 1);
        }
        throw new IOException("Record exceeds request limit (413): " + item.id());
    }
}
