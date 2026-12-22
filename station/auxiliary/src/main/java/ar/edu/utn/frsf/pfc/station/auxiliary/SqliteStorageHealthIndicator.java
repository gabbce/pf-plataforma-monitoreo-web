package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.sql.SQLException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("sqlite")
@ConditionalOnProperty(name = "station.storage.sqlite-path")
class SqliteStorageHealthIndicator implements HealthIndicator {

    private final StationStorage storage;

    SqliteStorageHealthIndicator(StationStorage storage) {
        this.storage = storage;
    }

    @Override
    public Health health() {
        try {
            storage.check();
            return Health.up().build();
        } catch (SQLException exception) {
            return Health.down().build();
        }
    }
}
