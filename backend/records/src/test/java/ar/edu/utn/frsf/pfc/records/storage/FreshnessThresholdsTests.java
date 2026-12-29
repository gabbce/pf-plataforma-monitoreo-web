package ar.edu.utn.frsf.pfc.records.storage;

import java.time.Duration;
import java.time.Instant;

import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.Freshness;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.FreshnessThresholds;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FreshnessThresholdsTests {

    @Test
    void evaluatesOnlyConfiguredDefinitionsAndNonFutureOccurrences() {
        var environment = new MockEnvironment().withProperty("pfc.records.freshness.rpm", "PT30S")
                .withProperty("pfc.records.freshness.coolant", "");
        var thresholds = Binder.get(environment).bind("pfc.records.freshness", FreshnessThresholds.class).get();
        var cut = Instant.EPOCH;
        assertThat(thresholds.evaluate("engine.coolant_temperature", cut, cut)).isEqualTo(Freshness.UNKNOWN);
        assertThat(thresholds.evaluate("engine.rpm", cut.plusNanos(1), cut)).isEqualTo(Freshness.UNKNOWN);
        assertThat(thresholds.evaluate("engine.rpm", cut, cut)).isEqualTo(Freshness.CURRENT);
        assertThat(thresholds.evaluate("engine.rpm", cut.minusSeconds(30).plusNanos(1), cut))
                .isEqualTo(Freshness.CURRENT);
        assertThat(thresholds.evaluate("engine.rpm", cut.minusSeconds(30), cut)).isEqualTo(Freshness.STALE);
        assertThat(thresholds.evaluate("engine.rpm", cut.minusSeconds(31), cut)).isEqualTo(Freshness.STALE);
    }

    @Test
    void rejectsNonPositiveThresholds() {
        assertThatThrownBy(() -> new FreshnessThresholds(Duration.ZERO, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FreshnessThresholds(null, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
