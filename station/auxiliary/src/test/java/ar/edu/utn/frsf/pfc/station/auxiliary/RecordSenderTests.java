package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

import ar.edu.utn.frsf.pfc.station.auxiliary.RecordSender.Settings;
import ar.edu.utn.frsf.pfc.station.auxiliary.RecordsClient.Response;
import ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Delivery;
import ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Sample;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecordSenderTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Settings DEFAULT = new Settings(100, 65536, 3, Duration.ofMillis(1));
    private static final Instant BASE = Instant.parse("2026-01-15T12:00:00.123456789Z");

    @TempDir
    Path directory;
    private StationStorage storage;

    @BeforeEach
    void prepare() throws Exception {
        var path = directory.resolve("station.sqlite");
        new SqliteDatabase(path, "000123", "producer").provision();
        storage = new StationStorage(path.toString(), "000123", "producer");
        storage.decide(new StationStorage.Configuration("v1", "{}"), "initial", BASE, null);
        storage.start("run", BASE, "{}");
        storage.start("other", BASE, "{}");
        storage.append("other", 0, sample("outside"));
    }

    private static Sample sample(String id) {
        return new Sample(id, BASE, "v1", "engine.coolant_temperature", "engine", null, "°C", "MISSING");
    }

    private void populate(int count) throws SQLException {
        for (int i = 0; i < count; i++) {
            storage.append("run", i, sample("id" + i));
        }
    }

    static Response accepted(byte[] body) {
        var results = new HashMap<String, Delivery>();
        for (var item : JSON.readTree(body).path("records")) {
            var id = item.path("recordId").stringValue();
            results.put(id, new Delivery(id, "ACCEPTED", "OPERATIONAL", null));
        }
        return new Response(200, results);
    }

    @Test
    void rejectsMalformedReceiptsAndRetriesOnlyUnconfirmedIdsOverHttp() throws Exception {
        populate(2);
        var token = directory.resolve("token");
        Files.writeString(token, "a".repeat(64));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var requests = new ArrayList<byte[]>();
        server.createContext("/integration/v1/records", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestBody().readAllBytes());
                var json = switch (calls.incrementAndGet()) {
                    case 1 -> """
                            {"results":[{"recordId":"id0","status":"ACCEPTED","storageClass":"REVIEW"}]} {}
                            """;
                    case 2 -> """
                            {"results":[{"recordId":"id1","status":"RETRY"},
                                        {"recordId":"id0","status":"ACCEPTED","storageClass":"OPERATIONAL"}]}
                            """;
                    default -> """
                            {"results":[{"recordId":"id1","status":"ALREADY_STORED","storageClass":"REVIEW"}]}
                            """;
                };
                var bytes = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        try (var platform = new PlatformClient(origin, token, Duration.ofSeconds(2), Duration.ofSeconds(3))) {
            var sender = new RecordSender(storage, new RecordsClient(platform)::post, DEFAULT);
            assertThat(sender.send("run", false).confirmed()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
        assertThat(requests).hasSize(3);
        assertThat(requests.get(0)).isEqualTo(requests.get(1));
        assertThat(accepted(requests.get(2)).results()).containsOnlyKeys("id1");
        assertThat(storage.deliveries("id0")).containsExactly(new Delivery("id0", "ACCEPTED", "OPERATIONAL", null));
        assertThat(storage.deliveries("id1")).extracting(Delivery::status).containsExactly("RETRY", "ALREADY_STORED");
    }

    @Test
    void sweepsBacklogAndServesNewDataDespitePersistentFailures() throws Exception {
        populate(6);
        var sender = new RecordSender(storage, body -> {
            var response = accepted(body);
            if (response.results().containsKey("outside")) {
                return new Response(413, Map.of());
            }
            if (response.results().containsKey("id0")) {
                response.results().put("id0", new Delivery("id0", "RETRY", null, "STORAGE_UNAVAILABLE"));
            }
            return response;
        }, new Settings(2, 65536, 1, Duration.ofMillis(1)));
        assertThat(sender.cycle()).isEqualTo(new RecordSender.Summary(0, 0, 2));
        storage.append("run", 6, sample("new"));
        assertThat(sender.cycle().confirmed()).isEqualTo(3);
        assertThat(storage.deliveries("new")).hasSize(1);
        assertThat(storage.deliveries("id5")).isEmpty();
        sender.cycle();
        sender.cycle();
        sender.cycle();
        assertThat(storage.pending(20)).extracting(r -> r.sample().recordId()).containsExactly("outside", "id0");
        assertThat(storage.deliveries("id0")).hasSize(2);
        assertThat(storage.deliveries("new")).hasSize(1);
    }

    public static void main(String[] args) throws Exception {
        try (var lock = DeliveryLock.acquire(Path.of(args[0]))) {
            Files.createFile(Path.of(args[1]));
            Thread.sleep(Duration.ofSeconds(30));
        }
    }

    @Test
    void coordinatesManualAndAutomaticSendersAcrossProcessesAndRecoversOnExit() throws Exception {
        var ready = directory.resolve("ready");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), getClass().getName(),
                storage.path().toString(), ready.toString()).inheritIO().start();
        var sender = new RecordSender(storage, RecordSenderTests::accepted, DEFAULT);
        try {
            for (int i = 0; i < 200 && process.isAlive() && !Files.exists(ready); i++) {
                Thread.sleep(50);
            }
            assertThat(ready).exists();
            assertThatThrownBy(sender::cycle).isInstanceOf(DeliveryLock.Busy.class);
            assertThatThrownBy(() -> sender.send(null, false)).isInstanceOf(DeliveryLock.Busy.class);
            assertThatThrownBy(() -> sender.send("other", true)).isInstanceOf(DeliveryLock.Busy.class);
            storage.append("run", 0, sample("concurrent"));
        } finally {
            process.destroyForcibly().waitFor();
        }
        assertThat(sender.cycle().confirmed()).isEqualTo(2);
        assertThat(sender.send("other", true).confirmed()).isOne();
    }

    @Test
    void stopsDuringHttpAndResumesWithoutAnActiveSimulation() throws Exception {
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var token = directory.resolve("token");
        Files.writeString(token, "b".repeat(64));
        var env = new MockEnvironment().withProperty("station.platform-url", "http://127.0.0.1:" + server.getAddress().getPort())
                .withProperty("station.token-file", token.toString());
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",
                Map.of("station.records.interval", Duration.ofMillis(25))));
        server.createContext("/integration/v1/records", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                if (calls.incrementAndGet() == 1) {
                    received.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                var bytes = """
                        {"results":[{"recordId":"outside","status":"ALREADY_STORED","storageClass":"OPERATIONAL"}]}
                        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var first = new RecordSynchronization(storage, env);
        var second = new RecordSynchronization(storage, env);
        try {
            first.run(null);
            assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
            first.shutdown();
            assertThat(calls.get()).isOne();
            assertThat(storage.pending(1)).hasSize(1);
            release.countDown();
            second.run(null);
            for (int i = 0; i < 100 && !storage.pending(1).isEmpty(); i++) {
                Thread.sleep(50);
            }
            assertThat(storage.pending(1)).isEmpty();
            assertThat(storage.deliveries("outside")).extracting(Delivery::status).containsExactly("ALREADY_STORED");
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            release.countDown();
            first.shutdown();
            second.shutdown();
            server.stop(0);
        }
    }

    @Test
    void correlatesPartialMixedResultsWithoutConfirmingAmbiguousOrForeignIds() throws Exception {
        populate(6);
        var calls = new AtomicInteger();
        var sender = new RecordSender(storage, body -> {
            if (calls.incrementAndGet() == 1) {
                return new Response(200, RecordsClient.parse(JSON.readTree("""
                        {"results":[
                        {"recordId":"id2","status":"REJECTED","reason":"INVALID_RECORD"},
                        {"recordId":"id0","status":"ALREADY_STORED","storageClass":"REVIEW"},
                        {"recordId":"id1","status":"RETRY","reason":"STORAGE_UNAVAILABLE"},
                        {"recordId":"outside","status":"ACCEPTED","storageClass":"OPERATIONAL"},
                        {"recordId":"id3","status":"ACCEPTED","storageClass":"OPERATIONAL"},
                        {"recordId":"id3","status":"RETRY","reason":"CATALOG_UNAVAILABLE"},
                        {"recordId":"id4","status":"ACCEPTED","storageClass":"BAD"}]}
                        """)));
            }
            assertThat(accepted(body).results().keySet()).containsExactlyInAnyOrder("id1", "id3", "id4", "id5");
            return new Response(200, Map.of("id1", new Delivery("id1", "RETRY", null, "STORAGE_UNAVAILABLE")));
        }, DEFAULT);
        assertThat(sender.send("run", false)).isEqualTo(new RecordSender.Summary(1, 1, 4));
        assertThat(calls.get()).isEqualTo(3);
        assertThat(storage.deliveries("id0").getFirst().storageClass()).isEqualTo("REVIEW");
        assertThat(storage.deliveries("id1")).hasSize(3);
        assertThat(storage.deliveries("id2").getFirst().reason()).isEqualTo("INVALID_RECORD");
        assertThat(storage.pending(10)).extracting(r -> r.sample().recordId())
                .containsExactly("outside", "id1", "id3", "id4", "id5");
    }

    @Test
    void measuresUtf8EnvelopeExactlyAndReplaysStoredSamplesDespiteConfigurationChange() throws Exception {
        populate(2);
        var page = storage.records("run");
        var full = RecordBatcher.body(RecordBatcher.split(storage.identity(), page, 65536).getFirst());
        assertThat(RecordBatcher.split(storage.identity(), page, full.length)).hasSize(1);
        var sample = JSON.readTree(full).path("records").get(0);
        assertThat(sample.path("payload").path("value").isNull()).isTrue();
        assertThat(sample.path("payload").path("unit").stringValue()).isEqualTo("°C");
        assertThat(sample.path("occurredAt").stringValue()).isEqualTo(BASE.toString());
        assertThat(sample.path("instanceId").stringValue()).isEqualTo("000123");
        var bodies = new ArrayList<byte[]>();
        var sender = new RecordSender(storage, body -> {
            assertThat(body.length).isLessThan(full.length);
            bodies.add(body);
            return accepted(body);
        }, new Settings(100, full.length - 1, 1, Duration.ofMillis(1)));
        sender.send("run", false);
        storage.decide(new StationStorage.Configuration("v2", "{\"v\":2}"), "update", BASE, null);
        sender.send("run", true);
        assertThat(bodies).hasSize(4);
        assertThat(bodies.get(2)).isEqualTo(bodies.get(0));
        assertThat(bodies.get(3)).isEqualTo(bodies.get(1));
        assertThatThrownBy(() -> sender.send(null, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sender.send("unknown", false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundsRetriesAndKeepsSnapshotWhileAnotherWriterAppends() throws Exception {
        populate(2);
        var calls = new AtomicInteger();
        var sender = new RecordSender(storage, body -> {
            switch (calls.incrementAndGet()) {
                case 1 -> {
                    try {
                        storage.append("run", 2, sample("later"));
                    } catch (SQLException failure) {
                        throw new AssertionError(failure);
                    }
                    throw new IOException("Lost response");
                }
                case 2 -> { return new Response(503, Map.of()); }
                default -> { return accepted(body); }
            }
        }, new Settings(1, 65536, 3, Duration.ofMillis(1)));
        assertThat(sender.send(null, false).confirmed()).isEqualTo(3);
        assertThat(storage.pending(10)).extracting(r -> r.sample().recordId()).containsExactly("later");
        assertThat(calls.get()).isEqualTo(5);
    }

    @Test
    void stopsOnAuthorizationOrOversizedSingletonWithoutLosingEarlierResults() throws Exception {
        populate(2);
        var sizes = new ArrayList<Integer>();
        var sender = new RecordSender(storage, body -> {
            var response = accepted(body);
            sizes.add(response.results().size());
            return response.results().containsKey("id1") ? new Response(413, Map.of()) : response;
        }, DEFAULT);
        assertThatThrownBy(() -> sender.send("run", false)).hasMessageContaining("413");
        assertThat(sizes).containsExactly(2, 1, 1);
        var calls = new AtomicInteger();
        var blocked = new RecordSender(storage, body -> {
            calls.incrementAndGet();
            return new Response(401, Map.of());
        }, DEFAULT);
        assertThatThrownBy(() -> blocked.send("run", false)).hasMessageContaining("401");
        assertThatThrownBy(() -> new RecordSender(storage, body -> {
            throw new AssertionError();
        }, new Settings(1, 1, 1, Duration.ofSeconds(1))).send("run", false)).hasMessageContaining("id1");
        assertThat(calls.get()).isOne();
        assertThat(storage.records("run")).extracting(StationStorage.Original::delivery)
                .containsExactly("CONFIRMED", "PENDING");
    }
}
