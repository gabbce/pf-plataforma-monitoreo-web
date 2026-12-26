package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.sql.SQLException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

final class ActivitySender {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final StationStorage storage;
    private final PlatformClient platform;
    private final InstantSource clock;
    private final ArrayBlockingQueue<String> wakeUp = new ArrayBlockingQueue<>(1);
    private volatile boolean disconnected;
    private Thread worker;

    ActivitySender(StationStorage storage, PlatformClient platform) {
        this(storage, platform, InstantSource.system());
    }

    ActivitySender(StationStorage storage, PlatformClient platform, InstantSource clock) {
        this.storage = storage;
        this.platform = platform;
        this.clock = clock;
    }

    void connectionLost() {
        disconnected = true;
    }

    void connected(String sessionId, boolean started) throws InterruptedException {
        if (!started && !disconnected) {
            return;
        }
        disconnected = false;
        if (worker == null) {
            // A one-shot CLI sender has no background synchronization worker.
            send(sessionId);
        } else {
            wakeUp.poll();
            wakeUp.offer(sessionId);
        }
    }

    void start(Duration interval, Duration recovery) {
        worker = Thread.ofVirtual().name("station-activity").start(() -> {
            try {
                String sessionId = null;
                while (!Thread.currentThread().isInterrupted()) {
                    var wait = send(sessionId) || interval.compareTo(recovery) <= 0 ? interval : recovery;
                    sessionId = wakeUp.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    void stop() throws InterruptedException {
        worker.interrupt();
        worker.join();
    }

    // No pulse is queued. Each wake-up reserves a new sequence only after durable START confirmation.
    private boolean send(String sessionId) throws InterruptedException {
        try {
            var reservation = storage.sessions().reserveActivity();
            if (reservation.isEmpty() || sessionId != null && !sessionId.equals(reservation.get().workSessionId())) {
                return true;
            }
            var activity = reservation.get();
            var identity = storage.identity();
            var request = platform.request("work-sessions/activity").header("Content-Type", "application/json");
            if (storage.sessions().current().filter(c -> "ON".equals(c.state())
                    && c.id().equals(activity.workSessionId())).isEmpty()) {
                return true;
            }
            var data = JSON.createObjectNode().put("instanceId", identity.instanceId())
                    .put("producerId", identity.producerId()).put("workSessionId", activity.workSessionId())
                    .put("sessionSequence", activity.sessionSequence()).put("activitySequence", activity.activitySequence())
                    .put("sentAt", clock.instant().toString());
            var response = platform.send(request.POST(BodyPublishers.ofByteArray(JSON.writeValueAsBytes(data))).build(),
                    BodyHandlers.discarding(), new WorkSessions.Permit(storage.sessions(), activity.workSessionId()));
            if (response.statusCode() != 204) {
                throw new IOException("HTTP " + response.statusCode());
            }
            disconnected = false;
            return true;
        } catch (SQLException | IOException failure) {
            disconnected = true;
            LoggerFactory.getLogger(ActivitySender.class).warn("Station activity unavailable: {}", failure.getMessage());
            return false;
        }
    }
}
