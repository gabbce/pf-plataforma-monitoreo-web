package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StationConfigurationTests {

    private static final String TOKEN = "b".repeat(64);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-02-01T00:00:00.123456789Z"), ZoneOffset.UTC);
    private static final String OFFER = """
            {"instanceId":"000123","configVersion":"v1","validFrom":"2026-01-01T00:00:00Z","validUntil":null,
             "parameters":{
               "engine.rpm.readInterval":{"value":1,"type":"INTEGER","minimum":1,"unit":"s"},
               "engine.rpm.recordInterval":{"value":60,"type":"INTEGER","minimum":1,"unit":"s"},
               "engine.coolant_temperature.readInterval":{"value":2,"type":"INTEGER","minimum":1,"unit":"s"},
               "engine.coolant_temperature.recordInterval":{"value":60,"type":"INTEGER","minimum":1,"unit":"s"}}}
            """;

    @TempDir
    Path directory;
    private final AtomicReference<String> offer = new AtomicReference<>(OFFER);
    private final List<String> posts = new CopyOnWriteArrayList<>();
    private volatile int ack = 204;
    private volatile int getStatus = 200;
    private HttpServer server;
    private StationStorage storage;
    private StationConfiguration configuration;
    private ConfigurationClient client;

    private StationStorage reopen() throws SQLException {
        return new StationStorage(directory.resolve("station.sqlite").toString(), "000123", "station +01");
    }

    @BeforeEach
    void start() throws Exception {
        new SqliteDatabase(directory.resolve("station.sqlite"), "000123", "station +01").provision();
        storage = reopen();
        configuration = new StationConfiguration(storage, CLOCK);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/integration/v1/", exchange -> {
            try (exchange) {
                var uri = exchange.getRequestURI();
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                } else if (exchange.getRequestMethod().equals("GET")
                        && uri.getPath().equals("/integration/v1/configuration")
                        && "instanceId=000123&producerId=station+%2B01".equals(uri.getRawQuery())) {
                    var data = offer.get().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
                    exchange.sendResponseHeaders(getStatus, data.length);
                    exchange.getResponseBody().write(data);
                } else if (exchange.getRequestMethod().equals("POST")
                        && uri.getPath().equals("/integration/v1/configuration-results")) {
                    posts.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    if (ack != 0) {
                        exchange.sendResponseHeaders(ack, -1);
                    }
                } else {
                    exchange.sendResponseHeaders(400, -1);
                }
            }
        });
        server.start();
        var file = Files.writeString(directory.resolve("credential"), TOKEN + "\n");
        client = new ConfigurationClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                file, Duration.ofSeconds(2), Duration.ofSeconds(3));
    }

    @AfterEach
    void close() {
        client.close();
        server.stop(0);
    }

    @Test
    void appliesOnceAcrossRestartsAndEquivalentJson() throws Exception {
        assertThatThrownBy(configuration::requireCurrent).isInstanceOf(IOException.class);
        configuration.prepare(client);
        offer.set(OFFER.replace("\"value\":1,\"type\":\"INTEGER\"", "\"type\":\"INTEGER\",\"value\":1"));
        new StationConfiguration(reopen(), CLOCK).prepare(client);
        assertThat(posts).hasSize(1);
        var body = JsonMapper.builder().build().readTree(posts.getFirst());
        assertThat(body.path("reportedAt").stringValue()).isEqualTo("2026-02-01T00:00:00.123456Z");
        assertThat(body.path("producerId").stringValue()).isEqualTo("station +01");
        assertThat(body.path("result").stringValue()).isEqualTo("APPLIED");
        assertThat(body.path("appliedConfigVersion").stringValue()).isEqualTo("v1");
        assertThat(storage.reports(true)).isEmpty();
        assertThat(configuration.requireCurrent().coolantTemperature().readSeconds()).isEqualTo(2);
        assertThat(storage.applied().orElseThrow().document()).doesNotContain(TOKEN);
    }

    @Test
    void recoversOfflineAndRetriesExactReportAfterLostResponse() throws Exception {
        ack = 0;
        assertThatThrownBy(() -> configuration.prepare(client)).isInstanceOf(IOException.class);
        var restarted = new StationConfiguration(reopen(), CLOCK);
        assertThat(restarted.requireCurrent().version()).isEqualTo("v1");
        assertThat(storage.reports(true)).hasSize(1);
        ack = 200;
        assertThatThrownBy(() -> restarted.sendPending(client)).hasMessageContaining("200");
        assertThat(storage.reports(true)).hasSize(1);
        ack = 204;
        getStatus = 503;
        assertThatThrownBy(() -> restarted.prepare(client)).hasMessageContaining("503");
        assertThat(posts).hasSizeGreaterThanOrEqualTo(3).containsOnly(posts.getFirst());
        assertThat(storage.reports(true)).isEmpty();
        assertThat(restarted.requireCurrent().version()).isEqualTo("v1");
    }

    @Test
    void rejectsInvalidSettingsOnceAndPreservesPreviousVersionAndCycleSnapshot() throws Exception {
        configuration.prepare(client);
        var cycle = configuration.requireCurrent();
        offer.set(OFFER.replace("v1", "v2").replace("\"value\":2", "\"value\":61"));
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> configuration.prepare(client)).hasMessageContaining("INCONSISTENT_INTERVALS");
        }
        assertThat(configuration.requireCurrent()).isEqualTo(cycle);
        assertThat(posts).hasSize(2);
        var report = storage.reports(false).getLast();
        assertThat(report.result()).isEqualTo("REJECTED");
        assertThat(report.version()).isEqualTo("v2");
        assertThat(report.appliedVersion()).isEqualTo("v1");
        assertThat(report.confirmed()).isTrue();
        offer.set(OFFER.replace("v1", "v3").replace("\"value\":2", "\"value\":3"));
        configuration.prepare(client);
        assertThat(cycle.coolantTemperature().readSeconds()).isEqualTo(2);
        assertThat(configuration.requireCurrent().coolantTemperature().readSeconds()).isEqualTo(3);
    }

    @Test
    void protectsKnownVersionAndRejectsWrongRecipientOrCorruptedEnvelope() throws Exception {
        configuration.prepare(client);
        for (var invalid : List.of("{", OFFER + "{}", OFFER.replace("000123", "123"),
                OFFER.replace("configVersion", "unknown"), OFFER.replace("validUntil", "validFrom"))) {
            offer.set(invalid);
            assertThatThrownBy(() -> configuration.prepare(client)).isInstanceOf(IOException.class);
        }
        offer.set(OFFER.replace("60", "30"));
        assertThatThrownBy(() -> configuration.prepare(client)).isInstanceOf(SQLException.class);
        assertThat(posts).hasSize(1);
        assertThat(configuration.requireCurrent().rpm().recordSeconds()).isEqualTo(60);
    }

    @Test
    void enforcesHalfOpenValidityOnReceiptAndRecoversLastAppliedOffline() throws Exception {
        offer.set(OFFER.replace("2026-01-01T00:00:00Z", CLOCK.instant().toString())
                .replace("null", "\"2026-02-02T00:00:00Z\""));
        configuration.prepare(client);
        var later = Clock.fixed(Instant.parse("2026-02-02T00:00:00Z"), ZoneOffset.UTC);
        var restarted = new StationConfiguration(reopen(), later);
        offer.set(offer.get().replace("v1", "v2"));
        assertThatThrownBy(() -> restarted.prepare(client)).hasMessageContaining("OUTSIDE_VALIDITY_PERIOD");
        assertThat(restarted.requireCurrent().version()).isEqualTo("v1");
    }

    @Test
    void rejectsInvalidIntervalsBeforeAnyGeneration() throws Exception {
        int i = 0;
        for (var invalid : List.of(OFFER.replace("2026-01", "2027-01"), OFFER.replace("INTEGER", "FLOAT"),
                OFFER.replace("\"s\"", "\"ms\""), OFFER.replace("engine.rpm.readInterval", "wrong"),
                OFFER.replace("\"minimum\":1", "\"minimum\":3"), OFFER.replace("\"value\":2", "\"value\":0"),
                OFFER.replace("\"value\":2", "\"value\":2.5"))) {
            offer.set(invalid.replace("v1", "invalid-" + i++));
            assertThatThrownBy(() -> configuration.prepare(client)).hasMessageContaining("rejected");
        }
        assertThat(storage.reports(false)).hasSize(i).allMatch(r -> r.appliedVersion() == null && r.confirmed());
        assertThatThrownBy(configuration::requireCurrent).isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 503})
    void failedQueryDoesNotProvisionOrMutate(int status) throws Exception {
        getStatus = status;
        assertThatThrownBy(() -> configuration.prepare(client)).hasMessageContaining("HTTP " + status);
        assertThat(configuration.current()).isEmpty();
        assertThat(storage.reports(false)).isEmpty();
    }

    @Test
    void missingReportPermissionLeavesTheDecisionPendingUntilExplicitRetry() throws Exception {
        ack = 403;
        assertThatThrownBy(() -> configuration.prepare(client)).hasMessageContaining("report failed: HTTP 403");
        var previous = storage.reports(true).getFirst();
        assertThat(previous.appliedVersion()).isEqualTo("v1");
        assertThat(configuration.requireCurrent().version()).isEqualTo("v1");
        ack = 204;
        new StationConfiguration(reopen(), CLOCK).sendPending(client);
        assertThat(posts).containsExactly(posts.getFirst(), posts.getFirst());
        assertThat(storage.reports(true)).isEmpty();
        assertThat(storage.reports(false)).singleElement().satisfies(report -> {
            assertThat(report.resultId()).isEqualTo(previous.resultId());
            assertThat(report.confirmed()).isTrue();
        });
    }

    @Test
    void missingOrInvalidSecretDoesNotPreventOfflineRecovery() throws Exception {
        configuration.prepare(client);
        var file = directory.resolve("credential");
        Files.writeString(file, TOKEN + "extra");
        assertThatThrownBy(() -> configuration.prepare(client)).isInstanceOf(IOException.class)
                .hasMessageNotContaining(TOKEN);
        Files.delete(file);
        var offline = new StationConfiguration(reopen(), CLOCK);
        assertThat(offline.requireCurrent().version()).isEqualTo("v1");
        assertThatThrownBy(() -> offline.prepare(client)).isInstanceOf(IOException.class);
        assertThat(posts).hasSize(1);
    }

    @Test
    void cannotSendAnUncommittedDecision() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("station.sqlite"));
                var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER fail_decision BEFORE INSERT ON configuration_result
                    BEGIN SELECT RAISE(ABORT, 'write failed'); END
                    """);
            assertThatThrownBy(() -> configuration.prepare(client)).isInstanceOf(SQLException.class);
        }
        assertThat(posts).isEmpty();
        assertThat(reopen().applied()).isEmpty();
    }

    @Test
    void concurrentDecisionsShareOneReport() throws Exception {
        var other = reopen();
        var document = new StationStorage.Configuration("v1", OFFER);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> storage.decide(document, "a", CLOCK.instant(), null));
            var b = executor.submit(() -> other.decide(document, "b", CLOCK.instant(), null));
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(storage.reports(true)).hasSize(1);
    }

    @Test
    void refusesCleartextRemoteOriginsAndCredentialsInUrls() {
        for (var url : List.of("http://example.org", "https://user@example.org", "http://localhost/path")) {
            assertThatThrownBy(() -> new ConfigurationClient(URI.create(url), directory.resolve("credential"),
                    Duration.ofSeconds(1), Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
