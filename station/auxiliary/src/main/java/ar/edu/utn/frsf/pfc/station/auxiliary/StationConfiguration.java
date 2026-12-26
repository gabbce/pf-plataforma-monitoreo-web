package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "station.storage.sqlite-path")
final class StationConfiguration {

    private final StationStorage storage;
    private final Clock clock;

    @Autowired
    StationConfiguration(StationStorage storage) {
        this(storage, Clock.systemUTC());
    }

    StationConfiguration(StationStorage storage, Clock clock) {
        this.storage = storage;
        this.clock = clock;
    }

    // Take one immutable snapshot per processing cycle. Recovery never depends on a remote request.
    Optional<MonitoringConfiguration> current() throws SQLException, IOException {
        var saved = storage.applied();
        if (saved.isEmpty()) {
            return Optional.empty();
        }
        var document = saved.get();
        var offer = ConfigurationOffer.parse(document.document().getBytes(StandardCharsets.UTF_8),
                storage.identity().instanceId());
        if (offer.rejection() != null || !document.version().equals(offer.settings().version())) {
            throw new IOException("Inconsistent local configuration");
        }
        return Optional.of(offer.settings());
    }

    MonitoringConfiguration requireCurrent() throws SQLException, IOException {
        return current().orElseThrow(() -> new IOException("Station requires an initial configuration"));
    }

    void prepare(ConfigurationClient client) throws IOException, InterruptedException, SQLException {
        // Finish a previously interrupted exchange before fetching another version.
        var permit = storage.sessions().permit();
        sendPending(client, permit);
        var offer = client.fetch(storage.identity(), permit);
        var now = clock.instant();
        var rejection = offer.rejection();
        if (rejection == null && !offer.settings().effectiveAt(now)) {
            rejection = "OUTSIDE_VALIDITY_PERIOD";
        }
        storage.decide(offer.document(), UUID.randomUUID().toString(), now.truncatedTo(ChronoUnit.MICROS),
                rejection, permit);
        sendPending(client, permit);
        if (rejection != null) {
            throw new IOException("Station rejected configuration: " + rejection);
        }
    }

    void sendPending(ConfigurationClient client) throws IOException, InterruptedException, SQLException {
        sendPending(client, storage.sessions().permit());
    }

    private void sendPending(ConfigurationClient client, WorkSessions.Permit permit)
            throws IOException, InterruptedException, SQLException {
        var identity = storage.identity();
        for (var report : storage.reports(true)) {
            client.send(identity, report, permit);
            storage.confirmReport(report.resultId());
        }
    }
}
