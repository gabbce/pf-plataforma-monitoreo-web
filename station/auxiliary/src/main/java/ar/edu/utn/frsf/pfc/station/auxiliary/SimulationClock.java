package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.time.Duration;
import java.time.Instant;

interface SimulationClock {

    Instant now();

    void await(Instant target) throws InterruptedException;

    SimulationClock SYSTEM = new SimulationClock() {
        @Override
        public Instant now() {
            return Instant.now();
        }

        @Override
        public void await(Instant target) throws InterruptedException {
            var delay = Duration.between(now(), target);
            if (delay.isPositive()) {
                Thread.sleep(delay);
            }
        }
    };
}
