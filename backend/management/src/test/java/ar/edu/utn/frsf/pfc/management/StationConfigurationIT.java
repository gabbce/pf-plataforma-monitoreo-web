package ar.edu.utn.frsf.pfc.management;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executors;

import ar.edu.utn.frsf.pfc.management.catalog.DemoFixtureLoader;
import ar.edu.utn.frsf.pfc.management.station.StationCredentials;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static ar.edu.utn.frsf.pfc.management.station.StationOperation.CONFIGURATION_READ;
import static ar.edu.utn.frsf.pfc.management.station.StationOperation.CONFIGURATION_RESULTS_WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StationConfigurationIT {

    private static final ManagementPostgres POSTGRES = new ManagementPostgres();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = "a".repeat(64);
    private static final String QUERY = "?instanceId=000123&producerId=station-a";
    private static final String OVERRIDE = """
            INSERT INTO parameter_assignment (type_id, parameter_key, instance_id, interval_seconds, valid_from, valid_until)
            VALUES ('embolsadora', 'engine.rpm.readInterval', '000123', 3,
                statement_timestamp() - interval '1 hour', statement_timestamp() + interval '1 hour')
            """;
    private static JdbcClient jdbc;
    private static StationCredentials credentials;

    @BeforeAll
    static void start() throws Exception {
        POSTGRES.start();
        jdbc = POSTGRES.jdbc();
        credentials = POSTGRES.bean(StationCredentials.class);
    }

    @AfterAll
    static void stop() {
        HTTP.close();
        POSTGRES.close();
    }

    @BeforeEach
    void prepare() {
        jdbc.sql("""
                TRUNCATE station_session_producer, station_credential_operation, station_credential, configuration_result,
                    configuration_version, parameter_assignment, parameter_definition
                """).update();
        POSTGRES.bean(DemoFixtureLoader.class).load();
        credentials.provision("000123", "station-a", Set.of(CONFIGURATION_READ, CONFIGURATION_RESULTS_WRITE),
                TOKEN.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void resolvesCompleteVersionOnceAndTracksContactWithoutClaimingApplication() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var concurrent = executor.submit(this::current);
            var config = current();
            assertThat(concurrent.get()).isEqualTo(config);
            assertThat(config.path("instanceId").stringValue()).isEqualTo("000123");
            assertThat(config.path("validFrom").stringValue()).isEqualTo("2026-01-15T12:00:00Z");
            assertThat(config.path("validUntil").isNull()).isTrue();
            var parameters = config.path("parameters");
            assertThat(parameters.size()).isEqualTo(4);
            assertThat(parameters.path("engine.rpm.readInterval")).isEqualTo(JSON.readTree("""
                    {"value":1,"unit":"s","type":"INTEGER","minimum":1}
                    """));
            assertThat(parameters.path("engine.coolant_temperature.readInterval").path("value").intValue()).isEqualTo(2);
            for (var key : Set.of("engine.rpm.recordInterval", "engine.coolant_temperature.recordInterval")) {
                assertThat(parameters.path(key).path("value").intValue()).isEqualTo(60);
            }
        }
        assertThat(count("configuration_version")).isOne();
        assertThat(count("configuration_result")).isZero();
        assertThat(count("station_credential WHERE last_authenticated_contact_at IS NOT NULL")).isOne();
    }

    @Test
    void appliesOnlyActiveOverridesAndPreservesPreviousVersionOnRejection() throws Exception {
        var original = current();
        var previous = original.path("configVersion").stringValue();
        assertThat(post(applied(previous), TOKEN)).isEqualTo(204);
        jdbc.sql(OVERRIDE).update();
        assertThatThrownBy(() -> jdbc.sql(OVERRIDE).update()).isInstanceOf(DataIntegrityViolationException.class);
        var updated = current();
        assertThat(updated.path("parameters").path("engine.rpm.readInterval").path("value").intValue()).isEqualTo(3);
        assertThat(updated.path("validUntil").isString()).isTrue();
        var offered = updated.path("configVersion").stringValue();
        assertThat(offered).isNotEqualTo(previous);
        var rejection = """
                {"resultId":"r2","instanceId":"000123","producerId":"station-a","configVersion":"%s",
                 "result":"REJECTED","reason":"unsupported interval","appliedConfigVersion":"%s"}
                """.formatted(offered, previous);
        assertThat(post(rejection, TOKEN)).isEqualTo(204);
        assertThat(post(rejection, TOKEN)).isEqualTo(204);
        assertThat(post(rejection.replace("unsupported interval", "other"), TOKEN)).isEqualTo(409);
        assertThat(jdbc.sql("""
                SELECT applied_config_version FROM configuration_result
                WHERE result = 'REJECTED' AND reason = 'unsupported interval' AND reported_at IS NULL
                """).query(String.class).single()).isEqualTo(previous);
        assertThat(jdbc.sql("""
                SELECT parameters -> 'engine.rpm.readInterval' ->> 'value' FROM configuration_version
                WHERE config_version = :version
                """).param("version", previous).query(String.class).single()).isEqualTo("1");
    }

    @Test
    void ignoresExpiredAndFutureAssignmentsAndNeverReturnsAPartialSet() throws Exception {
        jdbc.sql("""
                INSERT INTO parameter_assignment
                VALUES ('embolsadora','engine.rpm.readInterval','000123',3,'2026-01-01Z','2026-01-02Z'),
                       ('embolsadora','engine.rpm.readInterval','000123',4,'2100-01-01Z',NULL)
                """).update();
        var config = current();
        assertThat(config.path("parameters").path("engine.rpm.readInterval").path("value").intValue()).isOne();
        assertThat(config.path("validUntil").stringValue()).isEqualTo("2100-01-01T00:00:00Z");
        jdbc.sql("DELETE FROM parameter_assignment WHERE parameter_key = 'engine.rpm.recordInterval'").update();
        assertThat(get(QUERY, TOKEN).statusCode()).isEqualTo(404);
        assertThat(count("configuration_version")).isOne();
    }

    @Test
    void acceptsInitialRejectionWithoutAnAppliedVersionAndScopesVersionsByMachine() throws Exception {
        var offered = current().path("configVersion").stringValue();
        var rejection = """
                {"resultId":"r1","instanceId":"000123","producerId":"station-a","configVersion":"%s",
                 "result":"REJECTED","reason":"invalid interval","appliedConfigVersion":null}
                """.formatted(offered);
        assertThat(post(rejection, TOKEN)).isEqualTo(204);
        assertThat(post(applied(offered), TOKEN)).isEqualTo(409);
        assertThat(count("configuration_result WHERE applied_config_version IS NULL")).isOne();

        jdbc.sql("INSERT INTO machine_instance VALUES ('000124', 'embolsadora')").update();
        var other = "d".repeat(64);
        credentials.provision("000124", "station-a", Set.of(CONFIGURATION_READ, CONFIGURATION_RESULTS_WRITE),
                other.getBytes(StandardCharsets.US_ASCII));
        var response = get(QUERY.replace("000123", "000124"), other);
        var version = JSON.readTree(response.body()).path("configVersion").stringValue();
        assertThat(version).isNotBlank().isNotEqualTo(offered);
        assertThat(post(applied(offered).replace("000123", "000124"), other)).isEqualTo(409);
        assertThat(post(applied(version).replace("000123", "000124"), other)).isEqualTo(204);
        assertThat(count("configuration_result")).isEqualTo(2);
    }

    @Test
    void retriesAfterLostAckWithoutChangingFirstReceiptOrAcceptingConflicts() throws Exception {
        var body = applied(current().path("configVersion").stringValue());
        post(body, TOKEN);
        var receipt = "SELECT received_at::text FROM configuration_result";
        var first = jdbc.sql(receipt).query(String.class).single();
        assertThat(post(body, TOKEN)).isEqualTo(204);
        assertThat(post(body.replace("12:00", "12:01"), TOKEN)).isEqualTo(409);
        assertThat(jdbc.sql(receipt).query(String.class).single()).isEqualTo(first);
    }

    @Test
    void refusesMalformedReportsAndDoesNotAcknowledgeFailedStorage() throws Exception {
        var body = applied(current().path("configVersion").stringValue());
        assertThat(post(applied("unknown"), TOKEN)).isEqualTo(409);
        assertThat(post(body.replace("APPLIED", "REJECTED"), TOKEN)).isEqualTo(400);
        assertThat(post(body.replace("appliedConfigVersion", "unknown"), TOKEN)).isEqualTo(400);
        assertThat(post(body.replace("reportedAt", "resultId"), TOKEN)).isEqualTo(400);
        assertThat(post(body.replace("00Z", "00+01:00"), TOKEN)).isEqualTo(400);
        assertThat(post(body + "{}", TOKEN)).isEqualTo(400);
        assertThat(post(" ".repeat(4097), TOKEN)).isEqualTo(413);
        // Fail only at commit, after the INSERT has succeeded.
        jdbc.sql("""
                ALTER TABLE configuration_result ADD CONSTRAINT test_failure
                FOREIGN KEY (result_id) REFERENCES machine_instance (instance_id) DEFERRABLE INITIALLY DEFERRED
                """).update();
        try {
            assertThat(post(body, TOKEN)).isEqualTo(503);
            assertThat(count("configuration_result")).isZero();
        } finally {
            jdbc.sql("ALTER TABLE configuration_result DROP CONSTRAINT test_failure").update();
        }
        assertThat(post(body, TOKEN)).isEqualTo(204);
    }

    @Test
    void enforcesIdentityAndOperationOnBothEndpoints() throws Exception {
        var other = "b".repeat(64);
        credentials.provision("000123", "reader", Set.of(CONFIGURATION_READ), other.getBytes(StandardCharsets.US_ASCII));
        var writer = "c".repeat(64);
        credentials.provision("000123", "writer", Set.of(CONFIGURATION_RESULTS_WRITE),
                writer.getBytes(StandardCharsets.US_ASCII));
        var body = applied("unknown");
        assertThat(get(QUERY, "invalid").statusCode()).isEqualTo(401);
        assertThat(post(body, "invalid")).isEqualTo(401);
        assertThat(get(QUERY + "&instanceId=000123", TOKEN).statusCode()).isEqualTo(400);
        assertThat(get(QUERY.replace("station-a", "writer"), writer).statusCode()).isEqualTo(403);
        assertThat(post(body.replace("station-a", "reader"), other)).isEqualTo(403);
        for (var identity : Set.of("000123", "station-a")) {
            assertThat(get(QUERY.replace(identity, "other"), TOKEN).statusCode()).isEqualTo(403);
            assertThat(post(body.replace(identity, "other"), TOKEN)).isEqualTo(403);
        }
        assertThat(get(QUERY, other).statusCode()).isEqualTo(403);
        assertThat(post(body, other)).isEqualTo(403);
        credentials.revoke("000123", "station-a");
        assertThat(get(QUERY, TOKEN).statusCode()).isEqualTo(403);
        assertThat(post(body, TOKEN)).isEqualTo(403);
        assertThat(count("station_credential WHERE last_authenticated_contact_at IS NOT NULL")).isZero();
        assertThat(count("configuration_version")).isZero();
        assertThat(count("configuration_result")).isZero();
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    private String applied(String version) {
        return """
                {"instanceId":"000123","producerId":"station-a","resultId":"r1","configVersion":"%s",
                 "result":"APPLIED","appliedConfigVersion":"%s","reportedAt":"2026-01-15T12:00:00Z"}
                """.formatted(version, version);
    }

    private JsonNode current() throws Exception {
        var response = get(QUERY, TOKEN);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> get(String query, String token) throws Exception {
        return HTTP.send(request(query, token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private int post(String body, String token) throws Exception {
        var request = request("-results", token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private HttpRequest.Builder request(String suffix, String token) {
        var url = "http://127.0.0.1:" + POSTGRES.port() + "/integration/v1/configuration" + suffix;
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token);
    }
}
