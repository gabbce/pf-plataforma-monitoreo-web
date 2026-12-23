package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.math.BigDecimal;
import java.util.function.BiConsumer;

final class MeasurementProcessor {

    enum Signal {
        RPM("engine.rpm", "rpm"), COOLANT("engine.coolant_temperature", "°C");

        final String definition;
        final String unit;

        Signal(String definition, String unit) {
            this.definition = definition;
            this.unit = unit;
        }
    }

    enum Quality { VALID, MISSING, INVALID }

    record Reading(BigDecimal value, Quality quality) {
        Reading {
            if (quality == null || (quality == Quality.VALID) != (value != null)) {
                throw new IllegalArgumentException("Reading and quality disagree");
            }
        }
    }

    interface Source {
        Reading read(Signal signal, long second);
    }

    private final Source source;
    private final MonitoringConfiguration configuration;

    MeasurementProcessor(Source source, MonitoringConfiguration configuration) {
        this.source = source;
        this.configuration = configuration;
    }

    // Use the first actual reading on or after a recording boundary, even for uneven periods.
    boolean process(Signal signal, long second, BiConsumer<Signal, Reading> selected) {
        var intervals = signal == Signal.RPM ? configuration.rpm() : configuration.coolantTemperature();
        if (second % intervals.readSeconds() != 0) {
            return false;
        }
        var reading = source.read(signal, second);
        if (second % intervals.recordSeconds() < intervals.readSeconds()) {
            selected.accept(signal, reading);
        }
        return true;
    }
}
