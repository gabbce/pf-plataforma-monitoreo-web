package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

import org.springframework.core.env.Environment;

import tools.jackson.databind.json.JsonMapper;

final class ConfigurationClient implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PlatformClient platform;

    static ConfigurationClient from(Environment env) {
        return new ConfigurationClient(PlatformClient.from(env));
    }

    ConfigurationClient(URI origin, Path tokenFile, Duration connectTimeout, Duration timeout) {
        this(new PlatformClient(origin, tokenFile, connectTimeout, timeout));
    }

    private ConfigurationClient(PlatformClient platform) {
        this.platform = platform;
    }

    ConfigurationOffer fetch(StationStorage.Identity identity, WorkSessions.Permit permit)
            throws IOException, InterruptedException {
        var path = "configuration?instanceId=" + encode(identity.instanceId())
                + "&producerId=" + encode(identity.producerId());
        var request = platform.request(path).GET().header("Accept", "application/json").build();
        var response = platform.send(request, BodyHandlers.limiting(BodyHandlers.ofByteArray(), 65536), permit);
        if (response.statusCode() != 200) {
            throw new IOException("Configuration query failed: HTTP " + response.statusCode());
        }
        var type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
        if (!type.equalsIgnoreCase("application/json")) {
            throw new IOException("Expected JSON configuration");
        }
        return ConfigurationOffer.parse(response.body(), identity.instanceId());
    }

    void send(StationStorage.Identity identity, StationStorage.Report report, WorkSessions.Permit permit)
            throws IOException, InterruptedException {
        var body = JSON.createObjectNode()
                .put("instanceId", identity.instanceId()).put("producerId", identity.producerId())
                .put("resultId", report.resultId()).put("configVersion", report.version())
                .put("result", report.result()).put("appliedConfigVersion", report.appliedVersion())
                .put("reason", report.reason())
                .put("reportedAt", report.reportedAt() == null ? null : report.reportedAt().toString());
        var request = platform.request("configuration-results").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response = platform.send(request, BodyHandlers.discarding(), permit);
        if (response.statusCode() != 204) {
            throw new IOException("Configuration report failed: HTTP " + response.statusCode());
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        platform.close();
    }
}
