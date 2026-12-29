package ar.edu.utn.frsf.pfc.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiGatewayRoutingTests {

    private static final String WORK_SESSIONS = "/api/v1/machines/000123/work-sessions";
    private static final String WORK_SESSION = WORK_SESSIONS + "/00000000-0000-4000-8000-000000000101";

    private static HttpServer management;
    private static HttpServer records;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) throws IOException {
        management = startUpstream("management");
        records = startUpstream("records");
        registry.add("platform.management-url", () -> address(management));
        registry.add("platform.records-url", () -> address(records));
    }

    @AfterAll
    static void stopUpstreams() {
        if (management != null) {
            management.stop(0);
        }
        if (records != null) {
            records.stop(0);
        }
    }

    @Test
    void routesIntegrationOperationsToTheirService() throws Exception {
        assertRouted("POST", "/integration/v1/records", "records");
        assertRouted("POST", "/integration/v1/work-sessions/activity", "records");
        assertRouted("GET", "/integration/v1/configuration?instanceId=001", "management");
        assertRouted("POST", "/integration/v1/configuration-results", "management");
    }

    @Test
    void forwardsTheStationBearerAndRecordsBody() throws Exception {
        assertStationRequest("/integration/v1/records", "{\"records\":[{\"recordId\":\"example\"}]}", 200,
                "{\"results\":[]}");
    }

    @Test
    void forwardsTheStationBearerAndActivityBodyAndReturnsNoContent() throws Exception {
        assertStationRequest("/integration/v1/work-sessions/activity", "{\"activitySequence\":1}", 204, "");
    }

    private void assertStationRequest(String path, String payload, int status, String body) throws Exception {
        String authorization = "Bearer " + "a".repeat(64);
        var forwarded = new CompletableFuture<ForwardedStationRequest>();
        records.createContext(path, exchange -> {
            try (exchange) {
                forwarded.complete(new ForwardedStationRequest(exchange.getRequestMethod(),
                        exchange.getRequestURI().toString(), exchange.getRequestHeaders().getFirst("Authorization"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                if (status == 204) {
                    exchange.sendResponseHeaders(status, -1);
                    return;
                }
                var response = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        try {
            var response = send(request(path).header("Authorization", authorization)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build());
            assertThat(forwarded.get(5, TimeUnit.SECONDS))
                    .isEqualTo(new ForwardedStationRequest("POST", path, authorization, payload));
            assertThat(response.statusCode()).isEqualTo(status);
            assertThat(response.body()).isEqualTo(body);
        } finally {
            records.removeContext(path);
        }
    }

    @Test
    void routesWebReadsToManagementWithoutChangingTheirPaths() throws Exception {
        assertRouted("GET", "/api/v1/auth/csrf", "management");
        assertRouted("GET", "/api/v1/auth/csrf?purpose=logout", "management");
        assertRouted("GET", "/api/v1/machines", "management");
        assertRouted("GET", "/api/v1/machines/000123", "management");
    }

    @Test
    void forwardsLatestMeasurementsAndSessionCookieToRecords() throws Exception {
        assertRecordsRead("/api/v1/machines/000123/measurements/latest", "");
    }

    @Test
    void forwardsHistoryWithItsQueryAndSessionToRecords() throws Exception {
        assertRecordsRead("/api/v1/machines/000123/measurements/history",
                "?definitionId=engine.rpm&from=2026-01-15T12%3A00%3A00Z&to=2026-01-15T13%3A00%3A00Z"
                        + "&page=2&size=20&asOf=2026-01-15T14%3A00%3A00Z");
    }

    @Test
    void forwardsWorkSessionReadsWithTheirQueriesAndSessionCookieToRecords() throws Exception {
        String cutoff = "asOf=2026-01-15T14%3A00%3A00Z";
        String page = "from=2026-01-15T12%3A00%3A00Z&to=2026-01-15T13%3A00%3A00Z&page=2&size=20&" + cutoff;
        assertRecordsRead(WORK_SESSIONS, "?" + page);
        assertRecordsRead(WORK_SESSIONS + "/latest", "?" + cutoff);
        assertRecordsRead(WORK_SESSION, "?" + cutoff);
        assertRecordsRead(WORK_SESSION + "/measurements/latest", "?" + cutoff);
        assertRecordsRead(WORK_SESSION + "/measurements/history", "?definitionId=engine.rpm&" + page);
    }

    @Test
    void rejectsOtherWorkSessionMethodsAndPaths() throws Exception {
        assertNotRouted("POST", WORK_SESSIONS);
        assertNotRouted("POST", WORK_SESSIONS + "/latest");
        assertNotRouted("DELETE", WORK_SESSION);
        assertNotRouted("POST", WORK_SESSION + "/measurements/latest");
        assertNotRouted("POST", WORK_SESSION + "/measurements/history");
        assertNotRouted("GET", WORK_SESSIONS + "/");
        assertNotRouted("GET", WORK_SESSIONS + "/latest/");
        assertNotRouted("GET", WORK_SESSION + "/");
        assertNotRouted("GET", WORK_SESSION + "/activity");
        assertNotRouted("GET", WORK_SESSION + "/measurements");
        assertNotRouted("GET", WORK_SESSION + "/measurements/latest/");
        assertNotRouted("GET", WORK_SESSION + "/measurements/history/extra");
    }

    private void assertRecordsRead(String path, String query) throws Exception {
        String session = "PFC_SESSION=fixture-session";
        String payload = "{\"asOf\":\"2026-01-15T12:00:00Z\",\"items\":[]}";
        var forwarded = new CompletableFuture<String>();
        records.createContext(path, exchange -> {
            try (exchange) {
                forwarded.complete(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                        + exchange.getRequestHeaders().getFirst("Cookie"));
                var response = payload.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        try {
            var response = send(request(path + query).header("Cookie", session).GET().build());
            assertThat(forwarded.get(5, TimeUnit.SECONDS)).isEqualTo("GET " + path + query + " " + session);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
            assertThat(response.body()).isEqualTo(payload);
        } finally {
            records.removeContext(path);
        }
    }

    @Test
    void forwardsSessionRequestsAndCookies() throws Exception {
        String path = "/api/v1/auth/session";
        String loginBody = "{\"identifier\":\"reader\",\"password\":\"example\",\"rememberMe\":true}";
        String preAuthCookie = "PFC_LOGIN=context";
        String loginToken = "test-login-token";
        String logoutToken = "test-logout-token";
        String session = "PFC_SESSION=session";
        String remember = "PFC_REMEMBER=remember";
        String rememberCookie = remember + "; Path=/api/v1/auth; Max-Age=2592000; Secure; HttpOnly; SameSite=Lax";
        String clearedRemember = "PFC_REMEMBER=; Path=/api/v1/auth; Max-Age=0; Secure; HttpOnly; SameSite=Lax";
        String sessionCookie = "PFC_SESSION=session; Path=/api/v1; Secure; HttpOnly; SameSite=Lax";
        String clearedCookie = "PFC_SESSION=; Path=/api/v1; Max-Age=0; Secure; HttpOnly; SameSite=Lax";
        var forwardedLogin = new CompletableFuture<ForwardedAccessRequest>();
        var forwardedRead = new CompletableFuture<ForwardedAccessRequest>();
        var forwardedLogout = new CompletableFuture<ForwardedAccessRequest>();
        management.createContext(path, exchange -> {
            try (exchange) {
                var forwarded = accessRequest(exchange);
                if ("DELETE".equals(forwarded.method())) {
                    forwardedLogout.complete(forwarded);
                    exchange.getResponseHeaders().add("Set-Cookie", clearedCookie);
                    exchange.getResponseHeaders().add("Set-Cookie", clearedRemember);
                } else if ("GET".equals(forwarded.method())) {
                    forwardedRead.complete(forwarded);
                    exchange.sendResponseHeaders(200, -1);
                    return;
                } else {
                    forwardedLogin.complete(forwarded);
                    exchange.getResponseHeaders().add("Set-Cookie", sessionCookie);
                    exchange.getResponseHeaders().add("Set-Cookie", rememberCookie);
                }
                exchange.getResponseHeaders().add("Cache-Control", "no-store");
                exchange.sendResponseHeaders(204, -1);
            }
        });

        var login = send(request(path)
                .header("Cookie", preAuthCookie)
                .header("X-CSRF-TOKEN", loginToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(loginBody))
                .build());

        assertThat(forwardedLogin.get(5, TimeUnit.SECONDS)).isEqualTo(new ForwardedAccessRequest(
                "POST", path, preAuthCookie, loginToken, "application/json", loginBody));
        assertThat(login.statusCode()).isEqualTo(204);
        assertThat(login.headers().allValues("Set-Cookie")).containsExactlyInAnyOrder(sessionCookie, rememberCookie);
        assertThat(login.headers().allValues("Cache-Control")).containsExactly("no-store");

        var read = send(request(path).header("Cookie", session).GET().build());
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(forwardedRead.get(5, TimeUnit.SECONDS)).isEqualTo(new ForwardedAccessRequest(
                "GET", path, session, null, null, ""));

        var logout = send(request(path).header("Cookie", remember).header("X-CSRF-TOKEN", logoutToken).DELETE().build());

        assertThat(forwardedLogout.get(5, TimeUnit.SECONDS)).isEqualTo(new ForwardedAccessRequest(
                "DELETE", path, remember, logoutToken, null, ""));
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(logout.body()).isEmpty();
        assertThat(logout.headers().allValues("Set-Cookie")).containsExactlyInAnyOrder(clearedCookie, clearedRemember);
        assertThat(logout.headers().allValues("Cache-Control")).containsExactly("no-store");
    }

    @Test
    void forwardsActivityAndRestorationToManagement() throws Exception {
        assertSessionUpdate("/api/v1/auth/session/activity", "PFC_SESSION=session", "session-token");
        assertSessionUpdate("/api/v1/auth/session/restore", "PFC_LOGIN=context; PFC_REMEMBER=remember", "login-token");
    }

    private void assertSessionUpdate(String path, String cookies, String token) throws Exception {
        var forwarded = new CompletableFuture<ForwardedAccessRequest>();
        var payload = "{\"identity\":\"context\"}";
        management.createContext(path, exchange -> {
            try (exchange) {
                forwarded.complete(accessRequest(exchange));
                var response = payload.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        try {
            var response = send(request(path).header("Cookie", cookies).header("X-CSRF-TOKEN", token)
                    .POST(HttpRequest.BodyPublishers.noBody()).build());
            assertThat(forwarded.get(5, TimeUnit.SECONDS)).isEqualTo(new ForwardedAccessRequest(
                    "POST", path, cookies, token, null, ""));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
            assertThat(response.body()).isEqualTo(payload);
        } finally {
            management.removeContext(path);
        }
    }

    @Test
    void forwardsManagementSessionChallenge() throws Exception {
        String path = "/api/v1/machines/000999";
        String challenge = "Session realm=\"PFC\"";
        String problem = "{\"type\":\"about:blank\",\"title\":\"Session required\","
                + "\"status\":401,\"code\":\"SESSION_REQUIRED\"}";
        management.createContext(path, exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("WWW-Authenticate", challenge);
                exchange.getResponseHeaders().add("Cache-Control", "no-store");
                exchange.getResponseHeaders().add("Content-Type", "application/problem+json");
                var payload = problem.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(401, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });

        var response = send("GET", path);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly(challenge);
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.headers().allValues("Content-Type")).containsExactly("application/problem+json");
        assertThat(response.body()).isEqualTo(problem);
    }

    @Test
    void rejectsUnconfiguredMethodsAndPaths() throws Exception {
        assertNotRouted("GET", "/integration/v1/records");
        assertNotRouted("GET", "/integration/v1/work-sessions/activity");
        assertNotRouted("POST", "/integration/v1/work-sessions/activity/");
        assertNotRouted("POST", "/integration/v1/work-sessions/activity/extra");
        assertNotRouted("POST", "/internal/v1/station-authorizations/check-session-producer");
        assertNotRouted("POST", "/integration/v1/configuration");
        assertNotRouted("POST", "/integration/v1/configuration-results/extra");
        assertNotRouted("POST", "/integration/v1/records/");
        assertNotRouted("POST", "/internal/v1/station-authorizations/check");
        assertNotRouted("POST", "/internal/v1/station-authorizations/check-and-record-contact");
        assertNotRouted("POST", "/internal/v1/data-context/resolve");
        assertNotRouted("POST", "/internal/v1/web-machine-access/check");
        assertNotRouted("GET", "/api/unknown");
    }

    @Test
    void rejectsOtherWebMethodsAndPaths() throws Exception {
        assertNotRouted("POST", "/api/v1/auth/csrf");
        assertNotRouted("GET", "/api/v1/auth/session/");
        assertNotRouted("POST", "/api/v1/auth/session/");
        assertNotRouted("GET", "/api/v1/auth/session/extra");
        for (String path : new String[] {"/api/v1/auth/session/activity", "/api/v1/auth/session/restore"}) {
            assertNotRouted("GET", path);
            assertNotRouted("DELETE", path);
            assertNotRouted("POST", path + "/");
            assertNotRouted("POST", path + "/extra");
        }
        assertNotRouted("POST", "/api/v1/machines");
        assertNotRouted("HEAD", "/api/v1/machines/000123");
        assertNotRouted("GET", "/api/v1/auth/csrf/");
        assertNotRouted("POST", "/api/v1/auth/session/extra");
        assertNotRouted("DELETE", "/api/v1/auth/session/");
        assertNotRouted("DELETE", "/api/v1/auth/session/extra");
        assertNotRouted("PUT", "/api/v1/auth/session");
        assertNotRouted("GET", "/api/v1/machines/");
        assertNotRouted("GET", "/api/v1/machines/000123/");
        assertNotRouted("POST", "/api/v1/machines/000123/measurements/latest");
        assertNotRouted("GET", "/api/v1/machines/000123/measurements/latest/");
        assertNotRouted("POST", "/api/v1/machines/000123/measurements/history");
        assertNotRouted("GET", "/api/v1/machines/000123/measurements/history/");
        assertNotRouted("GET", "/api/v1/actuator/health");
        assertNotRouted("GET", "/integration/v1/auth/csrf");
        assertNotRouted("POST", "/api/v1/records");
    }

    private void assertRouted(String method, String path, String service) throws Exception {
        var response = send(method, path);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(service + " " + method + " " + path);
    }

    private void assertNotRouted(String method, String path) throws Exception {
        assertThat(send(method, path).statusCode()).as("%s %s", method, path).isEqualTo(404);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5));
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        return send(request(path).method(method, HttpRequest.BodyPublishers.noBody()).build());
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpServer startUpstream(String service) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var payload = (service + " " + exchange.getRequestMethod() + " " + exchange.getRequestURI())
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        return server;
    }

    private static String address(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static ForwardedAccessRequest accessRequest(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        return new ForwardedAccessRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                headers.getFirst("Cookie"), headers.getFirst("X-CSRF-TOKEN"), headers.getFirst("Content-Type"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private record ForwardedAccessRequest(String method, String path, String cookie, String csrfToken, String contentType,
            String body) {
    }

    private record ForwardedStationRequest(String method, String path, String authorization, String body) {
    }
}
