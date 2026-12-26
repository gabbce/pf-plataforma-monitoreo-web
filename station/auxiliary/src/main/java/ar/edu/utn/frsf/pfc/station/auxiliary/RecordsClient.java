package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import ar.edu.utn.frsf.pfc.station.auxiliary.StationStorage.Delivery;

final class RecordsClient {

    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final PlatformClient platform;

    RecordsClient(PlatformClient platform) {
        this.platform = platform;
    }

    record Response(int status, Map<String, Delivery> results) {
    }

    Response post(byte[] body) throws IOException, InterruptedException {
        return post(body, null);
    }

    Response post(byte[] body, Duration remaining) throws IOException, InterruptedException {
        return post(body, remaining, null);
    }

    Response post(byte[] body, Duration remaining, WorkSessions.Permit permit) throws IOException, InterruptedException {
        var request = platform.request("records").header("Content-Type", "application/json")
                .header("Accept", "application/json").POST(BodyPublishers.ofByteArray(body));
        if (remaining != null) {
            request.timeout(remaining);
        }
        var handler = BodyHandlers.limiting(BodyHandlers.ofByteArray(), 1_048_576);
        var response = permit == null ? platform.send(request.build(), handler)
                : platform.send(request.build(), handler, permit);
        var type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
        if (response.statusCode() != 200 || !type.equalsIgnoreCase("application/json")) {
            return new Response(response.statusCode(), Map.of());
        }
        try {
            return new Response(200, parse(JSON.readTree(response.body())));
        } catch (JacksonException e) {
            return new Response(200, Map.of());
        }
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }

    static Map<String, Delivery> parse(JsonNode body) {
        var results = new HashMap<String, Delivery>();
        if (body == null || !body.path("results").isArray()) {
            return results;
        }
        var seen = new HashSet<String>();
        for (var entry : body.path("results")) {
            var id = text(entry.path("recordId"));
            if (id == null || !seen.add(id)) {
                results.remove(id);
                continue;
            }
            var status = text(entry.path("status"));
            var storage = text(entry.path("storageClass"));
            var reason = text(entry.path("reason"));
            boolean valid = switch (status) {
                case "ACCEPTED", "ALREADY_STORED" -> ("OPERATIONAL".equals(storage) || "REVIEW".equals(storage))
                        && !entry.hasNonNull("reason");
                case "RETRY" -> !entry.hasNonNull("storageClass")
                        && (!entry.hasNonNull("reason") || (reason != null && !reason.isBlank()));
                case "REJECTED" -> !entry.hasNonNull("storageClass") && reason != null && !reason.isBlank();
                case null, default -> false;
            };
            if (valid) {
                results.put(id, new Delivery(id, status, storage, reason));
            }
        }
        return results;
    }
}
