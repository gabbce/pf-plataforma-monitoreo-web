package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class WorkSessionDeliveryTests {

    private static final Instant BASE = Instant.parse("2026-01-15T12:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final LinkedBlockingQueue<JsonNode> pulses = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<JsonNode> batches = new LinkedBlockingQueue<>();
    private final MockEnvironment env = new MockEnvironment();
    private StationStorage storage;
    private HttpServer server;

    @BeforeEach
    void prepare(@TempDir Path directory) throws Exception {
        var path = directory.resolve("station.sqlite");
        new SqliteDatabase(path, "000123", "producer").provision();
        storage = new StationStorage(path.toString(), "000123", "producer");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var token = Files.writeString(directory.resolve("token"), "b".repeat(64));
        env.setProperty("station.platform-url", "http://127.0.0.1:" + server.getAddress().getPort());
        env.setProperty("station.token-file", token.toString());
        env.setProperty("station.sessions.enabled", "true");
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "station.records.interval", Duration.ofMillis(30),
                "station.records.retry-delay", Duration.ofMillis(10))));
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void acknowledge(HttpExchange exchange) throws IOException {
        acknowledge(exchange, null);
    }

    private void acknowledge(HttpExchange exchange, String previouslyStored) throws IOException {
        try (exchange) {
            var records = JSON.readTree(exchange.getRequestBody()).path("records");
            batches.add(records);
            var body = JSON.createObjectNode();
            var results = body.putArray("results");
            for (var record : records) {
                var id = record.path("recordId").stringValue();
                results.addObject().put("recordId", id)
                        .put("status", id.equals(previouslyStored) ? "ALREADY_STORED" : "ACCEPTED")
                        .put("storageClass", "OPERATIONAL");
            }
            var response = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private void activity(boolean loseFirst) {
        var count = new AtomicInteger();
        server.createContext("/integration/v1/work-sessions/activity", exchange -> {
            try (exchange) {
                if (("Bearer " + "b".repeat(64)).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    pulses.add(JSON.readTree(exchange.getRequestBody()));
                }
                if (!loseFirst || count.incrementAndGet() > 1) {
                    exchange.sendResponseHeaders(204, -1);
                }
            }
        });
    }

    @Test
    void preservesLegacyDataAndGatesEveryV2Path() throws Exception {
        server.createContext("/integration/v1/records", this::acknowledge);
        activity(false);
        storage.decide(new StationStorage.Configuration("v1", "{}"), "init", BASE, null);
        storage.start("legacy", BASE, "{}");
        storage.append("legacy", 0, sample("old"));
        var cycle = storage.sessions().powerOn(BASE);
        var run = storage.simulations().start(BASE, ScenarioSource.load(null), SimulationStore.Mode.CONTINUOUS,
                null, BASE, "v1");
        storage.append(run, 0, sample("new"));
        env.setProperty("station.sessions.enabled", "false");
        try (var client = PlatformClient.from(env)) {
            var disabled = RecordSender.from(storage, client, env);
            assertThat(disabled.send(null, false)).isEqualTo(new RecordSender.Summary(1, 0, 2));
            assertThat(disabled.send(run, true).unanswered()).isOne();
            disabled.cycle();
            assertThat(batches).hasSize(1);
            var old = batches.remove().get(0);
            assertThat(old.path("schemaVersion").intValue()).isOne();
            assertThat(old.has("workSessionId")).isFalse();
            env.setProperty("station.sessions.enabled", "true");
            assertThat(RecordSender.from(storage, client, env).send(null, false).confirmed()).isEqualTo(2);
            var records = batches.remove();
            var start = records.get(0);
            assertThat(start.path("kind").stringValue()).isEqualTo("EVENT");
            assertThat(start.path("payload").isEmpty()).isTrue();
            assertThat(start.has("subsystemId") || start.has("appliedConfigVersion")).isFalse();
            var data = records.get(1);
            assertThat(data.path("kind").stringValue()).isEqualTo("DATA");
            assertThat(data.path("schemaVersion").intValue()).isEqualTo(2);
            assertThat(data.path("workSessionId").stringValue()).isEqualTo(cycle.id());
            assertThat(data.path("sessionSequence").longValue()).isOne();
            assertThat(data.path("appliedConfigVersion").stringValue()).isEqualTo("v1");
            assertThat(data.path("payload")).isEqualTo(old.path("payload"));
            assertThat(pulses).hasSize(1);
            env.setProperty("station.sessions.enabled", "false");
            PowerShutdown.execute(storage, env, BASE);
            assertThat(batches).isEmpty();
            assertThat(storage.pending(10)).hasSize(1);
        }
    }

    private static StationStorage.Sample sample(String id) {
        return new StationStorage.Sample(id, BASE, "v1", "engine.rpm", "engine", BigDecimal.ZERO, "rpm", "VALID");
    }

    @Test
    void recoversActivityOnDataDeliveryAndIgnoresAnOlderStart() throws Exception {
        activity(false);
        var requests = new AtomicInteger();
        server.createContext("/integration/v1/records", exchange -> {
            if (requests.incrementAndGet() == 2) {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    exchange.sendResponseHeaders(503, -1);
                }
            } else {
                acknowledge(exchange);
            }
        });
        storage.decide(new StationStorage.Configuration("v1", "{}"), "init", BASE, null);
        storage.sessions().powerOn(BASE);
        storage.sessions().cut();
        var active = storage.sessions().powerOn(BASE);
        var start = storage.pending(2).getLast().sample().recordId();
        storage.recordDelivery(new StationStorage.Delivery(start, "ACCEPTED", "OPERATIONAL", null));
        try (var client = PlatformClient.from(env)) {
            var sender = RecordSender.from(storage, client, env);
            assertThat(sender.send(null, false).confirmed()).isOne();
            assertThat(pulses).isEmpty();
            var run = storage.simulations().start(BASE, ScenarioSource.load(null), SimulationStore.Mode.CONTINUOUS,
                    null, BASE, "v1");
            storage.append(run, 0, sample("new"));
            assertThat(sender.send(run, false).confirmed()).isOne();
            assertThat(requests).hasValue(3);
            assertThat(pulses).hasSize(1);
            assertThat(pulses.remove().path("workSessionId").stringValue()).isEqualTo(active.id());
        }
    }

    @Test
    void recoversAfterMoreThanAnHourOfflineWithoutChangingCyclesOrReplayingPulses() throws Exception {
        var now = new AtomicReference<>(BASE);
        var online = new java.util.concurrent.atomic.AtomicBoolean(true);
        activity(false);
        server.createContext("/integration/v1/records", exchange -> {
            if (online.get()) {
                acknowledge(exchange);
            } else {
                try (exchange) {
                    batches.add(JSON.readTree(exchange.getRequestBody()).path("records"));
                    exchange.sendResponseHeaders(503, -1);
                }
            }
        });
        storage.decide(new StationStorage.Configuration("v1", "{}"), "init", BASE, null);
        var cycle = storage.sessions().powerOn(BASE);
        env.setProperty("station.records.attempts", "1");
        try (var platform = PlatformClient.from(env)) {
            var client = new RecordsClient(platform);
            var activity = new ActivitySender(storage, platform, now::get);
            var sender = new RecordSender(storage, (body, permit) -> client.post(body, null, permit),
                    RecordSender.Settings.from(env), activity);
            assertThat(sender.cycle().confirmed()).isOne();
            assertThat(batches.remove().get(0).path("kind").stringValue()).isEqualTo("EVENT");
            var first = pulses.remove();
            online.set(false);
            var run = storage.simulations().start(BASE, ScenarioSource.load(null), SimulationStore.Mode.CONTINUOUS,
                    null, BASE, "v1");
            storage.append(run, 0, sample("offline"));
            assertThatThrownBy(sender::cycle).isInstanceOf(IOException.class).hasMessageContaining("HTTP 503");
            assertThat(storage.pending(10)).hasSize(1);
            var pending = batches.remove();
            now.set(BASE.plusSeconds(3601));
            assertThat(storage.sessions().current()).contains(cycle);
            assertThat(pulses).isEmpty();
            online.set(true);
            assertThat(sender.send(null, false).confirmed()).isOne();
            assertThat(batches.remove()).isEqualTo(pending);
            var fresh = pulses.remove();
            assertThat(fresh.path("sentAt").stringValue()).isEqualTo(now.get().toString());
            assertThat(fresh.path("workSessionId").stringValue()).isEqualTo(cycle.id());
            assertThat(fresh.path("activitySequence").longValue())
                    .isGreaterThan(first.path("activitySequence").longValue());
            assertThat(pulses).isEmpty();
        }
    }

    @Test
    void staleRequestsAndConfigurationCannotCrossPowerTransitions() throws Exception {
        storage.sessions().powerOn(BASE);
        var permit = storage.sessions().permit();
        storage.sessions().powerOff(BASE);
        storage.sessions().powerOn(BASE.plusSeconds(2));
        var dispatched = new AtomicInteger();
        assertThatThrownBy(() -> permit.dispatch(dispatched::incrementAndGet)).isInstanceOf(SQLException.class);
        assertThat(dispatched).hasValue(0);
        assertThatThrownBy(() -> storage.decide(new StationStorage.Configuration("v1", "{}"),
                "stale", BASE, null, permit)).isInstanceOf(SQLException.class);
        assertThat(storage.applied()).isEmpty();
        assertThat(storage.reports(false)).isEmpty();
    }

    @Test
    void commandDeadlineIncludesContentionBeforeSavingTheClose() throws Exception {
        storage.sessions().powerOn(BASE);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + storage.path()); var sql = db.createStatement()) {
            sql.execute("BEGIN IMMEDIATE");
            long start = System.nanoTime();
            assertThatThrownBy(() -> SimulationCommands.execute(new String[]{"power-off",
                    "--station.storage.sqlite-path=" + storage.path(), "--station.instance-id=000123",
                    "--station.producer-id=producer", "--station.sessions.shutdown-timeout=300ms"}))
                    .isInstanceOfAny(java.util.concurrent.TimeoutException.class, IllegalStateException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            sql.execute("ROLLBACK");
        }
        assertThat(storage.sessions().current().orElseThrow().state()).isEqualTo("ON");
    }

    @Test
    void rejectsInvalidActivityCadence() {
        for (var interval : new Duration[]{Duration.ZERO, Duration.ofHours(1)}) {
            env.getPropertySources().addFirst(new MapPropertySource("cadence",
                    Map.of("station.sessions.activity-interval", interval)));
            assertThatThrownBy(() -> new RecordSynchronization(storage, env)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void wakesOnStartAndUsesFreshSequencesAfterLostResponseAndAtIntervalsWithoutARun() throws Exception {
        var cycle = storage.sessions().powerOn(BASE);
        server.createContext("/integration/v1/records", this::acknowledge);
        activity(true);
        env.getPropertySources().addFirst(new MapPropertySource("cadence",
                Map.of("station.sessions.activity-interval", Duration.ofMillis(400))));
        var synchronization = new RecordSynchronization(storage, env);
        var before = Instant.now();
        try {
            synchronization.run(null);
            for (int i = 1; i <= 3; i++) {
                var pulse = pulses.poll(5, TimeUnit.SECONDS);
                assertThat(pulse).isNotNull();
                assertThat(pulse.path("workSessionId").stringValue()).isEqualTo(cycle.id());
                assertThat(pulse.path("activitySequence").longValue()).isEqualTo(i);
                var sent = Instant.parse(pulse.path("sentAt").stringValue());
                assertThat(sent).isBetween(before, Instant.now());
                before = sent;
            }
            storage.sessions().cut();
            assertThat(pulses.poll(600, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            synchronization.shutdown();
        }
    }

    @Test
    void prioritizesEndWhileSenderIsBlockedAndCancelsOldRetriesEvenAfterNewPowerOn() throws Exception {
        storage.decide(new StationStorage.Configuration("v1", "{}"), "init", BASE, null);
        storage.sessions().powerOn(BASE);
        var run = storage.simulations().start(BASE, ScenarioSource.load(null), SimulationStore.Mode.CONTINUOUS,
                null, BASE, "v1");
        storage.append(run, 0, sample("queued"));
        env.setProperty("station.records.max-records", "1");
        var backlog = storage.pending(10);
        assertThat(backlog).hasSize(2);
        server.createContext("/integration/v1/records", this::acknowledge);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var sender = new RecordSender(storage, body -> {
            attempts.incrementAndGet();
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return new RecordsClient.Response(503, Map.of());
        }, RecordSender.Settings.from(env));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocked = executor.submit(sender::cycle);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                PowerShutdown.execute(storage, env, BASE.plusSeconds(2));
                var priority = batches.remove();
                assertThat(priority.size()).isOne();
                var end = priority.get(0);
                assertThat(end.path("definitionId").stringValue()).isEqualTo("station.session.ended");
                assertThat(storage.deliveries(end.path("recordId").stringValue()))
                        .extracting(StationStorage.Delivery::status).containsExactly("ACCEPTED");
                assertThat(storage.pending(5)).isEqualTo(backlog);
                assertThat(storage.simulations().active()).isEmpty();
                assertThatThrownBy(() -> PowerShutdown.execute(storage, env, BASE.plusSeconds(3)))
                        .isInstanceOf(IllegalStateException.class);
                storage.sessions().powerOn(BASE.plusSeconds(4));
            } finally {
                release.countDown();
            }
            assertThat(blocked.get().unanswered()).isOne();
            assertThat(attempts).hasValue(1);
            assertThat(batches).isEmpty();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void preservesEndWithoutALinkAndSendsItAutomaticallyOnNextPowerOn(CapturedOutput output) throws Exception {
        var cycle = storage.sessions().powerOn(BASE);
        var online = env.getRequiredProperty("station.platform-url");
        // Reserve a loopback port without a listener so the connection is refused.
        try (var offline = new Socket()) {
            offline.bind(new InetSocketAddress("127.0.0.1", 0));
            env.setProperty("station.platform-url", "http://127.0.0.1:" + offline.getLocalPort());
            PowerShutdown.execute(storage, env, BASE.plusSeconds(3));
        }
        assertThat(output.getAll()).contains("Session end pending: cannot connect to platform")
                .doesNotContain("Session end pending: null");
        var pending = storage.pending(10);
        assertThat(pending).hasSize(2);
        var end = pending.getLast().sample();
        assertThat(end.definitionId()).isEqualTo("station.session.ended");
        assertThat(storage.deliveries(end.recordId())).isEmpty();
        env.setProperty("station.platform-url", online);
        server.createContext("/integration/v1/records", this::acknowledge);
        var recovered = recoverOnNextPowerOn(end.recordId(), "ACCEPTED");
        assertThat(recovered.path("workSessionId").stringValue()).isEqualTo(cycle.id());
        assertThat(recovered.path("occurredAt").stringValue()).isEqualTo(BASE.plusSeconds(3).toString());
    }

    @Test
    void timesOutOnceAndResendsTheIdenticalPendingEndOnNextPowerOn() throws Exception {
        storage.sessions().powerOn(BASE);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var stored = new AtomicReference<String>();
        server.createContext("/integration/v1/records", exchange -> {
            if (calls.incrementAndGet() > 1) {
                acknowledge(exchange, stored.get());
                return;
            }
            try (exchange) {
                var records = JSON.readTree(exchange.getRequestBody()).path("records");
                stored.set(records.get(0).path("recordId").stringValue());
                batches.add(records);
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        env.getPropertySources().addFirst(new MapPropertySource("deadline",
                Map.of("station.sessions.shutdown-timeout", Duration.ofMillis(800))));
        long start = System.nanoTime();
        try {
            PowerShutdown.execute(storage, env, BASE.plusSeconds(3));
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            assertThat(storage.pending(10)).hasSize(2);
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
        }
        var priority = batches.remove();
        assertThat(priority.size()).isOne();
        var original = priority.get(0);
        assertThat(original.path("definitionId").stringValue()).isEqualTo("station.session.ended");
        assertThat(recoverOnNextPowerOn(stored.get(), "ALREADY_STORED")).isEqualTo(original);
        assertThat(calls).hasValue(2);
    }

    private JsonNode recoverOnNextPowerOn(String endId, String expectedStatus) throws Exception {
        var recovered = new StationStorage(storage.path().toString(), "000123", "producer");
        recovered.sessions().powerOn(BASE.plusSeconds(4));
        activity(false);
        var synchronization = new RecordSynchronization(recovered, env);
        try {
            synchronization.run(null);
            await().atMost(Duration.ofSeconds(5)).until(() -> recovered.pending(1).isEmpty());
        } finally {
            synchronization.shutdown();
        }
        assertThat(recovered.identity().lastSequence()).isEqualTo(3);
        assertThat(recovered.deliveries(endId)).extracting(StationStorage.Delivery::status)
                .containsExactly(expectedStatus);
        assertThat(batches).hasSize(1);
        var records = batches.remove();
        assertThat(records.size()).isEqualTo(3);
        assertThat(records.get(1).path("recordId").stringValue()).isEqualTo(endId);
        return records.get(1);
    }
}
