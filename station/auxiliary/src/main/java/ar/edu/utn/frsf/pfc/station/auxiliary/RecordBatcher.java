package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.json.JsonMapper;

final class RecordBatcher {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] PREFIX = "{\"records\":[".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SUFFIX = "]}".getBytes(StandardCharsets.UTF_8);

    record Item(String id, byte[] content, String startedSession) {
    }

    static List<List<Item>> split(StationStorage.Identity identity, List<StationStorage.Original> page, int maxBytes) {
        var batches = new ArrayList<List<Item>>();
        List<Item> batch = new ArrayList<>();
        int size = PREFIX.length + SUFFIX.length;
        for (var original : page) {
            var item = encode(identity, original);
            if (!batch.isEmpty() && (long) size + 1 + item.content().length > maxBytes) {
                batches.add(batch);
                batch = new ArrayList<>();
                size = PREFIX.length + SUFFIX.length;
            }
            size += (batch.isEmpty() ? 0 : 1) + item.content().length;
            batch.add(item);
        }
        if (!batch.isEmpty()) {
            batches.add(batch);
        }
        return batches;
    }

    private static Item encode(StationStorage.Identity identity, StationStorage.Original original) {
        var sample = original.sample();
        boolean linked = original.workSessionId() != null;
        var data = JSON.createObjectNode().put("schemaVersion", linked ? 2 : 1).put("recordId", sample.recordId())
                .put("instanceId", identity.instanceId()).put("producerId", identity.producerId())
                .put("sequence", original.sequence()).put("kind", original.event() ? "EVENT" : "DATA")
                .put("definitionId", sample.definitionId());
        if (linked) {
            data.put("workSessionId", original.workSessionId()).put("sessionSequence", original.sessionSequence());
        }
        if (!original.event()) {
            data.put("subsystemId", sample.subsystemId());
        }
        data.put("occurredAt", sample.occurredAt().toString()).put("timeValidity", "VALID");
        if (original.event()) {
            data.putObject("payload");
        } else {
            data.put("appliedConfigVersion", sample.appliedVersion());
            data.putObject("payload").put("value", sample.value()).put("unit", sample.unit())
                    .put("quality", sample.quality());
        }
        return new Item(sample.recordId(), JSON.writeValueAsBytes(data),
                "station.session.started".equals(sample.definitionId()) ? original.workSessionId() : null);
    }

    static byte[] body(List<Item> items) {
        var output = new ByteArrayOutputStream();
        output.writeBytes(PREFIX);
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                output.write(',');
            }
            output.writeBytes(items.get(i).content());
        }
        output.writeBytes(SUFFIX);
        return output.toByteArray();
    }
}
