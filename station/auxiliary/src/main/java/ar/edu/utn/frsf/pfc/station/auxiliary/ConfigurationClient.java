package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;

import org.springframework.core.env.Environment;

import tools.jackson.databind.json.JsonMapper;

final class ConfigurationClient implements AutoCloseable {

    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "[::1]", "host.docker.internal");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final URI endpoint;
    private final Path tokenFile;
    private final Duration timeout;
    private final HttpClient http;

    static ConfigurationClient from(Environment env) {
        return new ConfigurationClient(URI.create(env.getRequiredProperty("station.platform-url")),
                Path.of(env.getRequiredProperty("station.token-file")),
                env.getProperty("station.connect-timeout", Duration.class, Duration.ofSeconds(5)),
                env.getProperty("station.request-timeout", Duration.class, Duration.ofSeconds(10)));
    }

    ConfigurationClient(URI origin, Path tokenFile, Duration connectTimeout, Duration timeout) {
        if (origin.getHost() == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !("https".equals(origin.getScheme())
                    || ("http".equals(origin.getScheme()) && LOCAL.contains(origin.getHost())))) {
            throw new IllegalArgumentException("Expected HTTPS platform origin or local HTTP development origin");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("Invalid request timeout");
        }
        this.endpoint = origin.resolve("/integration/v1/");
        this.tokenFile = tokenFile;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    ConfigurationOffer fetch(StationStorage.Identity identity) throws IOException, InterruptedException {
        var path = "configuration?instanceId=" + encode(identity.instanceId())
                + "&producerId=" + encode(identity.producerId());
        var request = request(path).GET().header("Accept", "application/json").build();
        var response = http.send(request, BodyHandlers.limiting(BodyHandlers.ofByteArray(), 65536));
        if (response.statusCode() != 200) {
            throw new IOException("Configuration query failed: HTTP " + response.statusCode());
        }
        var type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
        if (!type.equalsIgnoreCase("application/json")) {
            throw new IOException("Expected JSON configuration");
        }
        return ConfigurationOffer.parse(response.body(), identity.instanceId());
    }

    void send(StationStorage.Identity identity, StationStorage.Report report) throws IOException, InterruptedException {
        var body = JSON.createObjectNode()
                .put("instanceId", identity.instanceId()).put("producerId", identity.producerId())
                .put("resultId", report.resultId()).put("configVersion", report.version())
                .put("result", report.result()).put("appliedConfigVersion", report.appliedVersion())
                .put("reason", report.reason())
                .put("reportedAt", report.reportedAt() == null ? null : report.reportedAt().toString());
        var request = request("configuration-results").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response = http.send(request, BodyHandlers.discarding());
        if (response.statusCode() != 204) {
            throw new IOException("Configuration report failed: HTTP " + response.statusCode());
        }
    }

    private HttpRequest.Builder request(String path) throws IOException {
        String token;
        try (var input = Files.newInputStream(tokenFile)) {
            token = new String(input.readNBytes(67), StandardCharsets.US_ASCII);
        }
        if (!token.matches("[0-9a-f]{64}(?:\\r?\\n)?")) {
            throw new IOException("Invalid Station credential file");
        }
        return HttpRequest.newBuilder(endpoint.resolve(path)).timeout(timeout)
                .header("Authorization", "Bearer " + token.stripTrailing());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        http.close();
    }
}
