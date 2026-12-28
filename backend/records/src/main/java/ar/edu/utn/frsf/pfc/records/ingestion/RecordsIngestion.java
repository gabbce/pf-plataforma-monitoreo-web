package ar.edu.utn.frsf.pfc.records.ingestion;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import ar.edu.utn.frsf.pfc.records.station.DataContextClient;
import ar.edu.utn.frsf.pfc.records.station.DataContextClient.TimeValidity;
import ar.edu.utn.frsf.pfc.records.station.StationAuthorizationClient;
import ar.edu.utn.frsf.pfc.records.station.StationAuthorizationClient.Decision;
import ar.edu.utn.frsf.pfc.records.storage.DataRecord;
import ar.edu.utn.frsf.pfc.records.storage.DataRecord.Quality;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.StorageClass;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.Activity;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.Original;
import com.fasterxml.jackson.annotation.JsonInclude;

import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;

@Service
class RecordsIngestion {

    private static final long AUTHORIZATION_BUDGET = Duration.ofSeconds(4).toNanos();
    private static final Pattern UTC_TIMESTAMP = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:[.][0-9]{1,9})?Z");
    private static final Set<String> RECORD_FIELDS = Set.of("schemaVersion", "recordId", "instanceId", "producerId",
            "sequence", "kind", "definitionId", "subsystemId", "occurredAt", "timeValidity", "appliedConfigVersion",
            "payload");
    private static final Set<String> EVENT_FIELDS = Set.of("schemaVersion", "recordId", "instanceId", "producerId",
            "sequence", "kind", "definitionId", "occurredAt", "timeValidity", "payload", "workSessionId",
            "sessionSequence");
    private static final Set<String> ACTIVITY_FIELDS = Set.of("instanceId", "producerId", "workSessionId",
            "sessionSequence", "activitySequence", "sentAt");
    private static final Set<String> PAYLOAD_FIELDS = Set.of("value", "unit", "quality");

    private final StationAuthorizationClient authorization;
    private final DataContextClient catalog;
    private final StoredDataRecords storage;
    private final MeasurementReads measurements;
    private final WorkSessionStore sessions;

    RecordsIngestion(StationAuthorizationClient authorization, DataContextClient catalog, StoredDataRecords storage,
            MeasurementReads measurements, WorkSessionStore sessions) {
        this.authorization = authorization;
        this.catalog = catalog;
        this.storage = storage;
        this.measurements = measurements;
        this.sessions = sessions;
    }

    enum ActivityResult {
        ACCEPTED, MALFORMED, DENIED, CONFLICT, UNAVAILABLE
    }

    ActivityResult activity(JsonNode json, String stationToken) {
        var received = Instant.now();
        Activity pulse;
        try {
            require(json.isObject() && json.propertyNames().equals(ACTIVITY_FIELDS));
            pulse = new Activity(requiredText(json.path("instanceId")), requiredText(json.path("producerId")),
                    sessionId(json), positive(json.path("sessionSequence")), positive(json.path("activitySequence")),
                    utc(json.path("sentAt")));
        } catch (IllegalArgumentException | DateTimeParseException failure) {
            return ActivityResult.MALFORMED;
        }
        var decision = authorization.checkSessionProducer(pulse.instanceId(), pulse.producerId(), stationToken);
        return switch (decision) {
            case DENIED -> ActivityResult.DENIED;
            case INVALID_SCOPE -> ActivityResult.MALFORMED;
            case UNAVAILABLE -> ActivityResult.UNAVAILABLE;
            case ALLOWED -> {
                try {
                    yield sessions.activity(pulse, received) ? ActivityResult.ACCEPTED : ActivityResult.CONFLICT;
                } catch (RuntimeException failure) {
                    yield ActivityResult.UNAVAILABLE;
                }
            }
        };
    }

    Receipt receive(List<Submission> batch, String stationToken) {
        var checked = new HashSet<Scope>();
        var invalidScopes = new HashSet<Scope>();
        var started = System.nanoTime();
        for (var submission : batch) {
            var scope = submission.scope();
            if (scope == null || !checked.add(scope)) {
                continue;
            }
            if (System.nanoTime() - started >= AUTHORIZATION_BUDGET) {
                return new Receipt(Decision.UNAVAILABLE, null);
            }
            boolean linked = batch.stream().anyMatch(item -> scope.equals(item.scope()) && item.version() == 2);
            var decision = linked
                    ? authorization.checkSessionProducer(scope.instanceId(), scope.producerId(), stationToken)
                    : authorization.checkAndRecordContact(scope.instanceId(), scope.producerId(), stationToken);
            boolean sessionAllowed = linked && decision == Decision.ALLOWED;
            if (linked && decision == Decision.DENIED
                    && batch.stream().anyMatch(item -> scope.equals(item.scope()) && item.version() == 1)) {
                // A legacy producer can still submit v1 records, but cannot write session evidence.
                if (System.nanoTime() - started >= AUTHORIZATION_BUDGET) {
                    return new Receipt(Decision.UNAVAILABLE, null);
                }
                decision = authorization.checkAndRecordContact(scope.instanceId(), scope.producerId(), stationToken);
            }
            if (decision == Decision.INVALID_SCOPE) {
                invalidScopes.add(scope);
                continue;
            }
            if (decision == Decision.UNAVAILABLE) {
                return new Receipt(decision, null);
            }
            if (decision == Decision.ALLOWED) {
                // A credential digest belongs to exactly one pair. No other scope can match this bearer.
                var results = batch.stream().map(item -> process(item, scope, invalidScopes, sessionAllowed)).toList();
                return new Receipt(decision, new Results(results));
            }
        }
        return new Receipt(Decision.DENIED, null);
    }

    private Acknowledgment process(Submission item, Scope scope, Set<Scope> invalidScopes,
            boolean sessionAllowed) {
        if (item.scope() == null || invalidScopes.contains(item.scope())) {
            return item.rejected(Reason.INVALID_RECORD);
        }
        if (!scope.equals(item.scope())) {
            return item.rejected(Reason.IDENTITY_OUT_OF_SCOPE);
        }
        var kind = item.json().path("kind");
        if (!identifier(kind)) {
            return item.rejected(Reason.INVALID_RECORD);
        }
        boolean linked = item.version() == 2;
        if (linked && !sessionAllowed) {
            return item.rejected(Reason.IDENTITY_OUT_OF_SCOPE);
        }
        boolean event = linked && kind.stringValue().equals("EVENT");
        if (!event && !kind.stringValue().equals("DATA")) {
            return item.rejected(Reason.UNSUPPORTED_KIND);
        }

        DataRecord record;
        Original original;
        try {
            record = event ? null : dataRecord(item);
            original = linked ? original(item, record) : null;
        } catch (IllegalArgumentException | DateTimeParseException failure) {
            return item.rejected(Reason.INVALID_RECORD);
        }

        try {
            if (!linked) {
                measurements.prepare();
            }
            var recognition = linked ? sessions.recognize(original) : storage.recognize(record);
            if (recognition.status() != StoredDataRecords.Status.NOT_FOUND) {
                return stored(item, recognition);
            }
            if (event) {
                return stored(item, sessions.store(original, null));
            }
        } catch (RuntimeException failure) {
            return item.retry(Reason.STORAGE_UNAVAILABLE);
        }
        var lookup = catalog.resolve(record.instanceId(), record.definitionId(), record.timeValidity(),
                record.occurredAt());
        return switch (lookup.status()) {
            case UNAVAILABLE -> item.retry(Reason.CATALOG_UNAVAILABLE);
            case INVALID_REQUEST -> item.rejected(Reason.INVALID_RECORD);
            case NOT_FOUND -> item.rejected(Reason.DATA_CONTEXT_NOT_FOUND);
            case RESOLVED -> store(item, record, original, lookup.context());
        };
    }

    private Acknowledgment store(Submission item, DataRecord record, Original original,
            DataContextClient.Context context) {
        if (!"NUMBER".equals(context.valueType()) || !record.payload().unit().equals(context.unit())
                || !Objects.equals(record.subsystemId(), context.subsystemId())) {
            return item.rejected(Reason.DATA_CONTEXT_MISMATCH);
        }
        try {
            return stored(item, original == null ? storage.store(record, context) : sessions.store(original, context));
        } catch (RuntimeException failure) {
            return item.retry(Reason.STORAGE_UNAVAILABLE);
        }
    }

    private Acknowledgment stored(Submission item, StoredDataRecords.Result result) {
        if (item.version() == 1 && result.storageClass() == StorageClass.OPERATIONAL) {
            try {
                measurements.confirmVisible(item.scope().instanceId(), item.recordId());
            } catch (RuntimeException failure) {
                return item.retry(Reason.STORAGE_UNAVAILABLE);
            }
        }
        return switch (result.status()) {
            case STORED -> new Acknowledgment(item.recordId(), Status.ACCEPTED, result.storageClass(), null);
            case ALREADY_STORED -> new Acknowledgment(item.recordId(), Status.ALREADY_STORED, result.storageClass(), null);
            case CONFLICT -> item.rejected(Reason.RECORD_ID_CONFLICT);
            case SESSION_CONFLICT -> item.rejected(Reason.SESSION_CONFLICT);
            case RETRY, NOT_FOUND -> item.retry(Reason.STORAGE_UNAVAILABLE);
        };
    }

    private static Original original(Submission item, DataRecord record) {
        var json = item.json();
        var session = sessionId(json);
        var ordinal = positive(json.path("sessionSequence"));
        if (record != null) {
            return Original.data(record, session, ordinal);
        }
        var definition = requiredText(json.path("definitionId"));
        var payload = json.path("payload");
        require(json.propertyNames().equals(EVENT_FIELDS) && payload.isObject() && payload.isEmpty());
        return Original.event(item.scope().instanceId(), item.recordId(), item.scope().producerId(),
                positive(json.path("sequence")), definition, utc(json.path("occurredAt")),
                TimeValidity.valueOf(requiredText(json.path("timeValidity"))), session, ordinal);
    }

    private static String sessionId(JsonNode json) {
        var id = requiredText(json.path("workSessionId"));
        require(UUID.fromString(id).toString().equals(id));
        return id;
    }

    private static long positive(JsonNode node) {
        require(node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0);
        return node.longValue();
    }

    private static DataRecord dataRecord(Submission item) {
        var json = item.json();
        var version = item.version();
        var sequence = json.path("sequence");
        var payload = json.path("payload");
        require(payload.isObject() && payload.propertyNames().equals(PAYLOAD_FIELDS));
        if (version == 2) {
            var definition = requiredText(json.path("definitionId"));
            require(json.size() == EVENT_FIELDS.size() + 2 && json.propertyNames().containsAll(EVENT_FIELDS)
                    && identifier(json.path("subsystemId")) && identifier(json.path("appliedConfigVersion"))
                    && (definition.equals("engine.rpm") || definition.equals("engine.coolant_temperature")));
            positive(sequence);
        } else {
            require(version == 1 && RECORD_FIELDS.containsAll(json.propertyNames()) && sequence.isIntegralNumber()
                    && sequence.canConvertToLong() && sequence.longValue() >= 0);
        }
        var timeValidity = TimeValidity.valueOf(requiredText(json.path("timeValidity")));
        var occurredAt = version == 2 ? utc(json.path("occurredAt")) : occurrence(json.path("occurredAt"));
        require(timeValidity != TimeValidity.VALID || occurredAt != null);

        var quality = Quality.valueOf(requiredText(payload.path("quality")));
        var value = payload.path("value");
        require(value.isNumber() || value.isNull());
        var number = value.isNull() ? null : value.decimalValue();
        require(quality == Quality.VALID ? number != null : number == null || number.signum() != 0);

        return new DataRecord(version, item.scope().instanceId(), item.recordId(), item.scope().producerId(),
                sequence.longValue(), requiredText(json.path("definitionId")), optionalText(json.path("subsystemId")),
                occurredAt, timeValidity, optionalText(json.path("appliedConfigVersion")),
                new DataRecord.Payload(number, requiredText(payload.path("unit")), quality));
    }

    private static Instant utc(JsonNode node) {
        var text = requiredText(node);
        require(UTC_TIMESTAMP.matcher(text).matches());
        return OffsetDateTime.parse(text).toInstant();
    }

    private static Instant occurrence(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        var text = requiredText(node);
        require(text.endsWith("Z"));
        return OffsetDateTime.parse(text).toInstant();
    }

    private static String optionalText(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : requiredText(node);
    }

    private static String requiredText(JsonNode node) {
        require(identifier(node));
        return node.stringValue();
    }

    private static boolean identifier(JsonNode value) {
        return value.isString() && !value.stringValue().isBlank() && value.stringValue().indexOf('\0') < 0;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid Station input");
        }
    }

    private record Scope(String instanceId, String producerId) {
    }

    record Submission(String recordId, Scope scope, JsonNode json) {

        int version() {
            var version = json.path("schemaVersion");
            return version.isIntegralNumber() && version.canConvertToInt() ? version.intValue() : -1;
        }

        static Submission from(JsonNode node) {
            var id = node.path("recordId");
            if (!node.isObject() || !identifier(id)) {
                return null;
            }
            var instance = node.path("instanceId");
            var producer = node.path("producerId");
            var scope = identifier(instance) && identifier(producer)
                    ? new Scope(instance.stringValue(), producer.stringValue()) : null;
            return new Submission(id.stringValue(), scope, node);
        }

        Acknowledgment rejected(Reason reason) {
            return new Acknowledgment(recordId, Status.REJECTED, null, reason);
        }

        Acknowledgment retry(Reason reason) {
            return new Acknowledgment(recordId, Status.RETRY, null, reason);
        }
    }

    record Receipt(Decision decision, Results results) {
    }

    record Results(List<Acknowledgment> results) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Acknowledgment(String recordId, Status status, StorageClass storageClass, Reason reason) {
    }

    enum Status {
        ACCEPTED, ALREADY_STORED, REJECTED, RETRY
    }

    enum Reason {
        INVALID_RECORD, UNSUPPORTED_KIND, IDENTITY_OUT_OF_SCOPE, DATA_CONTEXT_NOT_FOUND, DATA_CONTEXT_MISMATCH,
        RECORD_ID_CONFLICT, SESSION_CONFLICT, CATALOG_UNAVAILABLE, STORAGE_UNAVAILABLE
    }
}
