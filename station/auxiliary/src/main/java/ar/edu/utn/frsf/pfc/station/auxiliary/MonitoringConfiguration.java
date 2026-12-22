package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.time.Instant;

record MonitoringConfiguration(String version, Instant validFrom, Instant validUntil,
        Intervals rpm, Intervals coolantTemperature) {

    record Intervals(int readSeconds, int recordSeconds) {
        Intervals {
            if (readSeconds <= 0 || recordSeconds < readSeconds) {
                throw new IllegalArgumentException("INCONSISTENT_INTERVALS");
            }
        }
    }

    boolean effectiveAt(Instant time) {
        return !time.isBefore(validFrom) && (validUntil == null || time.isBefore(validUntil));
    }
}
