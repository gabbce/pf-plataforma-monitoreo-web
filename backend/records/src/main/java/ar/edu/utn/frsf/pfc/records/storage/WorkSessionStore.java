package ar.edu.utn.frsf.pfc.records.storage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import ar.edu.utn.frsf.pfc.records.station.DataContextClient.Context;
import ar.edu.utn.frsf.pfc.records.station.DataContextClient.TimeValidity;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Result;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.StorageClass;
import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoIterable;

import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import static com.mongodb.client.model.Accumulators.max;
import static com.mongodb.client.model.Accumulators.min;
import static com.mongodb.client.model.Aggregates.group;
import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.sort;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.ne;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;

@Component
public final class WorkSessionStore {

    static final String ACTIVITY = "work_session_activity";
    static final String START = "station.session.started";
    static final String END = "station.session.ended";

    private final MongoCollection<Document> originals;
    private final MongoCollection<Document> signals;
    private final MeasurementReads visibility;
    private final StoredDataRecords records;
    private final Clock clock;
    private final Duration inactivity;
    private final Duration maxAge;
    private final Duration skew;

    @Autowired
    WorkSessionStore(MongoClient client, @Value("${spring.mongodb.database}") String database,
            @Value("${pfc.records.storage-operation-timeout-ms:5000}") long timeoutMillis,
            MeasurementReads visibility, StoredDataRecords records,
            @Value("${pfc.sessions.inactivity:PT60M}") Duration inactivity,
            @Value("${pfc.sessions.activity-max-age:PT1M}") Duration maxAge,
            @Value("${pfc.sessions.clock-skew:PT10S}") Duration skew,
            @Value("${pfc.sessions.activity-interval:PT5M}") Duration interval) {
        this(client.getDatabase(database).withTimeout(timeoutMillis, TimeUnit.MILLISECONDS), visibility, records,
                Clock.systemUTC(), inactivity, maxAge, skew, interval);
    }

    WorkSessionStore(MongoDatabase database, MeasurementReads visibility, StoredDataRecords records,
            Clock clock, Duration inactivity, Duration maxAge, Duration skew, Duration interval) {
        if (!maxAge.isPositive() || skew.isNegative() || !interval.isPositive()
                || interval.plus(maxAge).plus(skew).compareTo(inactivity) >= 0) {
            throw new IllegalArgumentException("Invalid work session timing policy");
        }
        this.originals = database.getCollection(StoredDataRecords.COLLECTION);
        this.signals = database.getCollection(ACTIVITY);
        this.visibility = visibility;
        this.records = records;
        this.clock = clock;
        this.inactivity = inactivity;
        this.maxAge = maxAge;
        this.skew = skew;
    }

    public record Original(String instanceId, String recordId, String producerId, long sequence, String definitionId,
            Instant occurredAt, TimeValidity timeValidity, String workSessionId, long sessionSequence, DataRecord data) {

        public static Original data(DataRecord data, String workSessionId, long sessionSequence) {
            return new Original(data.instanceId(), data.recordId(), data.producerId(), data.sequence(),
                    data.definitionId(), data.occurredAt(), data.timeValidity(), workSessionId, sessionSequence, data);
        }

        public static Original event(String instanceId, String recordId, String producerId, long sequence,
                String definitionId, Instant occurredAt, TimeValidity timeValidity, String workSessionId,
                long sessionSequence) {
            if (!START.equals(definitionId) && !END.equals(definitionId)) {
                throw new IllegalArgumentException("Unknown session event");
            }
            return new Original(instanceId, recordId, producerId, sequence, definitionId, occurredAt,
                    timeValidity, workSessionId, sessionSequence, null);
        }

        private Document document() {
            var original = data != null ? StoredDataRecords.original(data)
                    : new Document("schemaVersion", 2).append("instanceId", instanceId)
                            .append("recordId", recordId).append("producerId", producerId)
                            .append("sequence", sequence).append("kind", "EVENT").append("definitionId", definitionId)
                            .append("occurredAt", occurredAt == null ? null : occurredAt.toString())
                            .append("timeValidity", timeValidity.name()).append("payload", new Document());
            return original.append("workSessionId", workSessionId).append("sessionSequence", sessionSequence);
        }

        private Bson key() {
            return and(eq("instanceId", instanceId), eq("recordId", recordId));
        }
    }

    public record Activity(String instanceId, String producerId, String workSessionId, long sessionSequence,
            long activitySequence, Instant sentAt) {
    }

    public Result recognize(Original record) {
        synchronized (visibility) {
            try {
                visibility.reconcileSessions();
                return records.recognize(record.key(), record.document());
            } catch (MongoException | IllegalStateException unavailable) {
                return Result.of(Status.RETRY);
            }
        }
    }

    public Result store(Original record, Context context) {
        synchronized (visibility) {
            try {
                // Catalog lookup is outside the lock. A replay may have won in the meantime.
                var validated = visibility.reconcileSessions();
                var existing = records.recognize(record.key(), record.document());
                if (existing.status() != Status.NOT_FOUND) {
                    return existing;
                }
                if (conflicts(record)) {
                    return Result.of(Status.SESSION_CONFLICT);
                }
                var storageClass = record.data() != null ? StoredDataRecords.storageClass(record.data(), context)
                        : record.timeValidity() == TimeValidity.VALID ? StorageClass.OPERATIONAL : StorageClass.REVIEW;
                var received = clock.instant();
                var document = new Document("instanceId", record.instanceId()).append("recordId", record.recordId())
                        .append("original", record.document()).append("receivedAt", received.toString())
                        .append("storageClass", storageClass.name());
                if (record.data() != null) {
                    document.append("context", StoredDataRecords.snapshot(context));
                }
                if (storageClass == StorageClass.OPERATIONAL) {
                    document.append("occurredAtSecond", record.occurredAt().getEpochSecond())
                            .append("occurredAtNano", record.occurredAt().getNano());
                }
                visibility.publishSession(validated, document, false);
                // The unique key is shared with independent legacy writers.
                var winner = records.recognize(record.key(), record.document());
                return switch (winner.status()) {
                    case ALREADY_STORED -> new Result(Status.STORED, storageClass, received);
                    case CONFLICT -> winner;
                    default -> Result.of(Status.RETRY);
                };
            } catch (MongoException | IllegalStateException unavailable) {
                return Result.of(Status.RETRY);
            }
        }
    }

    private boolean conflicts(Original record) {
        var owner = and(eq("instanceId", record.instanceId()), eq("original.producerId", record.producerId()),
                eq("original.schemaVersion", 2));
        var id = eq("original.workSessionId", record.workSessionId());
        var ordinal = eq("original.sessionSequence", record.sessionSequence());
        if (exists(and(owner, or(and(id, ne("original.sessionSequence", record.sessionSequence())),
                and(ordinal, ne("original.workSessionId", record.workSessionId())),
                eq("original.sequence", record.sequence()))))) {
            return true;
        }
        var cycle = and(owner, id);
        if (record.data() == null && exists(and(cycle, eq("original.definitionId", record.definitionId())))) {
            return true;
        }
        if (record.timeValidity() != TimeValidity.VALID) {
            return false;
        }
        var operational = and(cycle, eq("storageClass", "OPERATIONAL"));
        var at = record.occurredAt();
        if (record.data() == null) {
            boolean start = START.equals(record.definitionId());
            var limit = occurrence(operational, start);
            return limit != null && (start ? at.isAfter(limit) : at.isBefore(limit));
        }
        var start = eventTime(operational, START);
        var end = eventTime(operational, END);
        return start != null && at.isBefore(start) || end != null && at.isAfter(end);
    }

    private boolean exists(Bson filter) {
        return originals.find(filter).projection(include("_id")).first() != null;
    }

    private Instant eventTime(Bson cycle, String definition) {
        return occurrence(and(cycle, eq("original.definitionId", definition)), false);
    }

    private Instant occurrence(Bson filter, boolean first) {
        var fields = new String[] {"occurredAtSecond", "occurredAtNano"};
        var item = originals.find(filter).sort(first ? ascending(fields) : descending(fields))
                .projection(include("occurredAtSecond", "occurredAtNano")).first();
        return item == null ? null : Instant.ofEpochSecond(item.getLong("occurredAtSecond"),
                item.getInteger("occurredAtNano"));
    }

    public boolean activity(Activity pulse, Instant received) {
        synchronized (visibility) {
            var validated = visibility.reconcileSessions();
            var age = Duration.between(pulse.sentAt(), received);
            if (age.compareTo(maxAge) > 0 || age.compareTo(skew.negated()) < 0) {
                return false;
            }
            var owner = and(eq("instanceId", pulse.instanceId()), eq("original.producerId", pulse.producerId()),
                    eq("storageClass", "OPERATIONAL"), eq("original.schemaVersion", 2));
            var cycle = and(owner, eq("original.workSessionId", pulse.workSessionId()),
                    eq("original.sessionSequence", pulse.sessionSequence()));
            if (!exists(and(cycle, eq("original.definitionId", START)))
                    || exists(and(cycle, eq("original.definitionId", END)))
                    || exists(and(owner, gt("original.sessionSequence", pulse.sessionSequence())))
                    || signals.find(and(eq("instanceId", pulse.instanceId()), eq("workSessionId", pulse.workSessionId()),
                            gte("activitySequence", pulse.activitySequence()))).projection(include("_id")).first() != null) {
                return false;
            }

            // The evidence itself is the durable high-water mark. Persist the policy at receipt time.
            var document = new Document("instanceId", pulse.instanceId()).append("producerId", pulse.producerId())
                    .append("workSessionId", pulse.workSessionId()).append("sessionSequence", pulse.sessionSequence())
                    .append("activitySequence", pulse.activitySequence()).append("sentAt", pulse.sentAt().toString())
                    .append("receivedAtSecond", received.getEpochSecond()).append("receivedAtNano", received.getNano())
                    .append("receivedAt", received.toString()).append("expiresAt", received.plus(inactivity).toString());
            visibility.publishSession(validated, document, true);
            return true;
        }
    }

    public enum State { IN_PROGRESS, END_UNCONFIRMED, FINISHED }

    public record Session(String workSessionId, long sequence, State status, Instant startedAt, Instant endedAt,
            Long durationSeconds) {
    }

    private static Bson visibleCycles(String instanceId, Instant asOf) {
        return and(eq("instanceId", instanceId), eq("storageClass", "OPERATIONAL"),
                eq("original.schemaVersion", 2), lte("visibleAtMicros", MeasurementReads.micros(asOf)));
    }

    boolean contains(String instanceId, String id, Instant asOf) {
        return exists(and(visibleCycles(instanceId, asOf), eq("original.workSessionId", id)));
    }

    Optional<String> latestId(String instanceId, Instant asOf) {
        var latest = originals.find(visibleCycles(instanceId, asOf)).sort(descending("original.sessionSequence"))
                .projection(include("original.workSessionId")).first();
        return Optional.ofNullable(latest).map(doc -> doc.get("original", Document.class).getString("workSessionId"));
    }

    record Cycle(String id, long sequence, Instant first, Instant last, boolean started, boolean ended, boolean hasData) {
        private static Instant time(Document value) {
            return Instant.ofEpochSecond(value.getLong("seconds"), value.getInteger("nanos"));
        }

        private static Cycle read(Document row) {
            return new Cycle(row.getString("_id"), row.getLong("sequence"), time(row.get("first", Document.class)),
                    time(row.get("last", Document.class)), row.getBoolean("started"), row.getBoolean("ended"),
                    row.getBoolean("hasData"));
        }
    }

    MongoIterable<Cycle> cycles(String instanceId, Instant asOf) {
        return grouped(visibleCycles(instanceId, asOf));
    }

    private MongoIterable<Cycle> grouped(Bson filter) {
        // A compound BSON value keeps nanosecond ordering without rounding to BSON Date.
        // Ingestion enforces that START and END, when present, bound all operational originals.
        var time = new Document("seconds", "$occurredAtSecond").append("nanos", "$occurredAtNano");
        return originals.aggregate(List.of(match(filter),
                group("$original.workSessionId", max("sequence", "$original.sessionSequence"),
                        min("first", time), max("last", time),
                        max("started", new Document("$eq", List.of("$original.definitionId", START))),
                        max("ended", new Document("$eq", List.of("$original.definitionId", END))),
                        max("hasData", new Document("$eq", List.of("$original.kind", "DATA")))),
                sort(descending("sequence")))).map(Cycle::read);
    }

    public Optional<Session> at(String instanceId, String workSessionId, Instant asOf) {
        visibility.checkCut(asOf);
        var owner = visibleCycles(instanceId, asOf);
        var cycle = grouped(and(owner, eq("original.workSessionId", workSessionId))).first();
        return Optional.ofNullable(cycle).map(item -> project(instanceId, item,
                exists(and(owner, gt("original.sessionSequence", item.sequence()))), asOf));
    }

    Session project(String instanceId, Cycle cycle, boolean hasSuccessor, Instant asOf) {
        var start = cycle.started() ? cycle.first() : null;
        Instant end = null;
        State status;
        Long duration = null;
        if (cycle.ended() || hasSuccessor) {
            status = State.FINISHED;
            end = cycle.last();
            if (start != null && (cycle.ended() || cycle.hasData())) {
                duration = Duration.between(start, end).getSeconds();
            }
        } else {
            // Concurrent authorization can invert the order of receipt and publication.
            var latest = signals.find(and(eq("instanceId", instanceId), eq("workSessionId", cycle.id()),
                            lte("visibleAtMicros", MeasurementReads.micros(asOf))))
                    .sort(descending("receivedAtSecond", "receivedAtNano", "activitySequence"))
                    .projection(include("expiresAt")).first();
            boolean active = latest != null && asOf.isBefore(Instant.parse(latest.getString("expiresAt")));
            status = active ? State.IN_PROGRESS : State.END_UNCONFIRMED;
        }
        return new Session(cycle.id(), cycle.sequence(), status, start, end, duration);
    }
}
