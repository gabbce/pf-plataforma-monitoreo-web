package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.core.env.Environment;

import ar.edu.utn.frsf.pfc.station.auxiliary.RecordBatcher.Item;
import ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Delivery;

final class RecordSender {

    @FunctionalInterface
    interface Transport {
        RecordsClient.Response post(byte[] body) throws IOException, InterruptedException;
    }

    record Settings(int maxRecords, int maxBytes, int attempts, Duration retryDelay) {
        Settings {
            if (maxRecords < 1 || maxBytes < 1 || attempts < 1 || attempts > 10
                    || !retryDelay.isPositive() || retryDelay.compareTo(Duration.ofSeconds(30)) > 0) {
                throw new IllegalArgumentException("Invalid record delivery limits");
            }
        }

        static Settings from(Environment env) {
            return new Settings(env.getProperty("station.records.max-records", Integer.class, 100),
                    env.getProperty("station.records.max-bytes", Integer.class, 65536),
                    env.getProperty("station.records.attempts", Integer.class, 3),
                    env.getProperty("station.records.retry-delay", Duration.class, Duration.ofSeconds(1)));
        }
    }

    private final StationStorage storage;
    private final Transport transport;
    private final Settings settings;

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
                total = total.plus(deliver(batch));
            }
            cursor = page.getLast().sequence();
        }
        return total;
    }

    private Summary deliver(List<Item> batch) throws SQLException, IOException, InterruptedException {
        long confirmed = 0;
        long rejected = 0;
        var delay = settings.retryDelay();
        for (int attempt = 1; attempt <= settings.attempts(); attempt++) {
            if (attempt > 1) {
                Thread.sleep(delay);
                delay = delay.compareTo(Duration.ofSeconds(15)) >= 0 ? Duration.ofSeconds(30) : delay.multipliedBy(2);
            }
            var body = RecordBatcher.body(batch);
            if (body.length > settings.maxBytes()) {
                throw oversized(batch.getFirst());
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
                    throw oversized(batch.getFirst());
                }
                int middle = batch.size() / 2;
                return new Summary(confirmed, rejected, 0).plus(deliver(batch.subList(0, middle)))
                        .plus(deliver(batch.subList(middle, batch.size())));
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

    private static IOException oversized(Item item) {
        return new IOException("Record exceeds request limit (413): " + item.id());
    }
}
