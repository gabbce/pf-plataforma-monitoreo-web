package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import ar.edu.utn.frsf.pfc.station.auxiliary.MeasurementProcessor.Quality;
import ar.edu.utn.frsf.pfc.station.auxiliary.MeasurementProcessor.Reading;
import ar.edu.utn.frsf.pfc.station.auxiliary.MeasurementProcessor.Signal;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ScenarioSource implements MeasurementProcessor.Source {

    private static final Set<String> FIELDS = Set.of("name", "seconds", "rpm", "coolant");
    private final List<Stage> stages = new ArrayList<>();
    private final long period;
    private final String document;

    static ScenarioSource load(Path file) throws IOException {
        try (var input = file == null ? ScenarioSource.class.getResourceAsStream("/engine-scenario.json")
                : Files.newInputStream(file)) {
            return new ScenarioSource(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    ScenarioSource(String json) {
        JsonNode root = JsonMapper.builder().build().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(json);
        if (root == null || root.size() != 1 || !root.path("stages").isArray() || root.path("stages").isEmpty()) {
            throw new IllegalArgumentException("Expected a nonempty stages array");
        }
        long total = 0;
        for (var stage : root.path("stages")) {
            var seconds = stage.path("seconds");
            if (!stage.isObject() || !stage.propertyNames().equals(FIELDS) || !stage.path("name").isString()
                    || stage.path("name").stringValue().isBlank() || !seconds.isIntegralNumber()
                    || !seconds.canConvertToInt() || seconds.intValue() < 1) {
                throw new IllegalArgumentException("Invalid scenario stage");
            }
            stages.add(new Stage(seconds.intValue(), Ramp.parse(stage.path("rpm")), Ramp.parse(stage.path("coolant"))));
            total = Math.addExact(total, seconds.intValue());
        }
        period = total;
        document = root.toString();
    }

    String document() {
        return document;
    }

    @Override
    public Reading read(Signal signal, long second) {
        long offset = second % period;
        for (var stage : stages) {
            if (offset < stage.seconds()) {
                var ramp = signal == Signal.RPM ? stage.rpm() : stage.coolant();
                return ramp.at(offset, stage.seconds(), signal == Signal.RPM ? 0 : 2);
            }
            offset -= stage.seconds();
        }
        throw new IllegalStateException("Invalid scenario offset");
    }

    private record Stage(int seconds, Ramp rpm, Ramp coolant) {
    }

    private record Ramp(BigDecimal start, BigDecimal end, Quality quality) {

        static Ramp parse(JsonNode node) {
            if (node.isString() && Set.of("INVALID", "MISSING").contains(node.stringValue())) {
                return new Ramp(null, null, Quality.valueOf(node.stringValue()));
            }
            if (!node.isArray() || node.size() != 2 || !node.get(0).isNumber() || !node.get(1).isNumber()) {
                throw new IllegalArgumentException("Expected a numeric pair, MISSING or INVALID");
            }
            return new Ramp(node.get(0).decimalValue(), node.get(1).decimalValue(), Quality.VALID);
        }

        Reading at(long offset, int seconds, int scale) {
            if (quality != Quality.VALID) {
                return new Reading(null, quality);
            }
            var weighted = start.multiply(BigDecimal.valueOf(seconds - offset)).add(end.multiply(BigDecimal.valueOf(offset)));
            return new Reading(weighted.divide(BigDecimal.valueOf(seconds), scale, RoundingMode.HALF_UP), quality);
        }
    }
}
