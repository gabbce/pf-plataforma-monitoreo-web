package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

record ConfigurationOffer(StationStorage.Configuration document, MonitoringConfiguration settings, String rejection) {

    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final Set<String> KEYS = Set.of("engine.rpm.readInterval", "engine.rpm.recordInterval",
            "engine.coolant_temperature.readInterval", "engine.coolant_temperature.recordInterval");

    static ConfigurationOffer parse(byte[] bytes, String instance) throws IOException {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (JacksonException invalid) {
            throw new IOException("Malformed configuration JSON");
        }
        if (root == null || !root.isObject() || !instance.equals(root.path("instanceId").stringValue())
                || !root.path("configVersion").isString() || root.path("configVersion").stringValue().isBlank()
                || root.path("configVersion").stringValue().indexOf('\0') >= 0
                || !root.has("validFrom") || !root.has("parameters")) {
            throw new IOException("Invalid configuration envelope or recipient");
        }
        var version = root.path("configVersion").stringValue();
        var document = new StationStorage.Configuration(version, root.toString());
        try {
            var start = utc(root.path("validFrom"));
            var end = root.hasNonNull("validUntil") ? utc(root.path("validUntil")) : null;
            if (end != null && !end.isAfter(start)) {
                throw new IllegalArgumentException("INVALID_PERIOD");
            }
            var parameters = root.path("parameters");
            if (!parameters.isObject() || !parameters.propertyNames().equals(KEYS)) {
                throw new IllegalArgumentException("INVALID_PARAMETER_SET");
            }
            var settings = new MonitoringConfiguration(version, start, end, intervals(parameters, "engine.rpm"),
                    intervals(parameters, "engine.coolant_temperature"));
            return new ConfigurationOffer(document, settings, null);
        } catch (DateTimeException invalid) {
            return new ConfigurationOffer(document, null, "INVALID_PERIOD");
        } catch (IllegalArgumentException invalid) {
            return new ConfigurationOffer(document, null, invalid.getMessage());
        }
    }

    private static Instant utc(JsonNode value) {
        if (!value.isString() || !value.stringValue().endsWith("Z")) {
            throw new IllegalArgumentException("INVALID_PERIOD");
        }
        return Instant.parse(value.stringValue());
    }

    private static MonitoringConfiguration.Intervals intervals(JsonNode parameters, String key) {
        return new MonitoringConfiguration.Intervals(seconds(parameters.path(key + ".readInterval")),
                seconds(parameters.path(key + ".recordInterval")));
    }

    private static int seconds(JsonNode parameter) {
        var value = parameter.path("value");
        var minimum = parameter.path("minimum");
        if (!parameter.isObject() || parameter.size() != 4
                || !"INTEGER".equals(parameter.path("type").stringValue())
                || !"s".equals(parameter.path("unit").stringValue())
                || !minimum.isIntegralNumber() || !minimum.canConvertToInt() || minimum.intValue() < 1
                || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < minimum.intValue()) {
            throw new IllegalArgumentException("INVALID_INTERVAL");
        }
        return value.intValue();
    }
}
