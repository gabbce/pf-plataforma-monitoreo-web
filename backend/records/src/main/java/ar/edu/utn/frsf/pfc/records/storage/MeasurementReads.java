package ar.edu.utn.frsf.pfc.records.storage;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.UpdateResult;

import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import static com.mongodb.client.model.Aggregates.limit;
import static com.mongodb.client.model.Aggregates.match;
import static com.mongodb.client.model.Aggregates.sort;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Filters.exists;
import static com.mongodb.client.model.Filters.gt;
import static com.mongodb.client.model.Filters.gte;
import static com.mongodb.client.model.Filters.lt;
import static com.mongodb.client.model.Filters.lte;
import static com.mongodb.client.model.Filters.or;
import static com.mongodb.client.model.Sorts.ascending;
import static com.mongodb.client.model.Sorts.descending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;

@Component
@EnableConfigurationProperties(MeasurementReads.FreshnessThresholds.class)
public final class MeasurementReads {

    static final String STATE_COLLECTION = "record_visibility";
    private static final String STATE_ID = "latest";
    private static final String OPERATIONAL = "OPERATIONAL";
    private static final String RPM = "engine.rpm";
    private static final String COOLANT = "engine.coolant_temperature";
    private static final List<String> DEFINITIONS = List.of(RPM, COOLANT);
    private static final long MICROS_PER_SECOND = 1_000_000;

    private final MongoCollection<Document> originals;
    private final MongoCollection<Document> stateCollection;
    private final MongoCollection<Document> activity;
    private final Clock clock;
    private final FreshnessThresholds thresholds;
    private boolean prepared;

    @Autowired
    public MeasurementReads(MongoClient client, @Value("${spring.mongodb.database}") String database,
            @Value("${pfc.records.storage-operation-timeout-ms:5000}") long timeoutMillis,
            FreshnessThresholds thresholds) {
        this(client.getDatabase(database), Clock.systemUTC(), timeoutMillis, thresholds);
    }

    MeasurementReads(MongoDatabase database, Clock clock, long timeoutMillis, FreshnessThresholds thresholds) {
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("The storage operation timeout must be positive");
        }
        var durable = database.withWriteConcern(WriteConcern.W1.withJournal(true))
                .withTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
        this.originals = durable.getCollection(StoredDataRecords.COLLECTION);
        this.stateCollection = durable.getCollection(STATE_COLLECTION);
        this.activity = durable.getCollection(WorkSessionStore.ACTIVITY);
        this.clock = clock;
        this.thresholds = thresholds;
    }

    // In P1 one Records process orders cuts, publication and session writes on this monitor.
    // Legacy DATA can be inserted independently, but are invisible until publication.
    public synchronized void prepare() {
        if (prepared) {
            return;
        }
        var state = recover();
        if (!state.legacyComplete()) {
            // The ingestion path calls prepare before inserting any new originals.
            var unpublished = and(eq("storageClass", OPERATIONAL), exists("visibleAtMicros", false));
            for (var original = originals.find(unpublished).first(); original != null;
                    original = originals.find(unpublished).first()) {
                state = publish(state, original);
            }
            save(state, state.floorMicros(), null, true);
        }
        prepared = true;
    }

    public synchronized void confirmVisible(String chassis, String recordId) {
        prepare();
        var state = recover();
        var original = originals.find(and(eq("instanceId", chassis), eq("recordId", recordId),
                eq("storageClass", OPERATIONAL))).first();
        if (original == null) {
            throw unavailable();
        }
        if (!original.containsKey("visibleAtMicros")) {
            publish(state, original);
        }
    }

    public Latest latest(String chassis) {
        var cut = issueCut();
        return readAt(chassis, cut);
    }

    public Latest latestAt(String chassis, Instant asOf) {
        // Past cuts require no new watermark advance. Reconciliation keeps future
        // callers out when publication state cannot be confirmed.
        checkCut(asOf);
        return readAt(chassis, asOf);
    }

    synchronized Instant issueCut() {
        prepare();
        var state = recover();
        var cut = micros(clock.instant());
        if (cut < state.floorMicros()) {
            throw unavailable();
        }
        // Persist the cut before returning it. The next publication must be strictly
        // later, even after a restart or with more than one event per clock tick.
        save(state, cut, null, true);
        return instant(cut);
    }

    synchronized void checkCut(Instant asOf) {
        prepare();
        var state = recover();
        if (micros(asOf) > state.floorMicros() || asOf.isAfter(clock.instant())) {
            throw new InvalidVisibilityCut();
        }
    }

    public HistoryPage history(HistoryQuery query) {
        return readHistory(query, issueCut());
    }

    public HistoryPage historyAt(HistoryQuery query, Instant asOf) {
        checkCut(asOf);
        return readHistory(query, asOf);
    }

    private HistoryPage readHistory(HistoryQuery query, Instant cut) {
        return historyWithin(visibleMeasurements(query.chassis(), query.definitionId(), cut),
                query.from(), query.to(), query.page(), query.size(), cut);
    }

    HistoryPage sessionHistory(String chassis, String id, String definition, Instant from, Instant to,
            BigInteger page, int size, Instant cut) {
        return historyWithin(and(visibleMeasurements(chassis, definition, cut), sessionFilter(id)),
                from, to, page, size, cut);
    }

    private HistoryPage historyWithin(Bson scope, Instant from, Instant to, BigInteger page, int size, Instant cut) {
        var filter = from == null ? scope : and(scope,
                or(gt("occurredAtSecond", from.getEpochSecond()),
                        and(eq("occurredAtSecond", from.getEpochSecond()), gte("occurredAtNano", from.getNano()))),
                or(lt("occurredAtSecond", to.getEpochSecond()),
                        and(eq("occurredAtSecond", to.getEpochSecond()), lt("occurredAtNano", to.getNano()))));
        long total = originals.countDocuments(filter);
        var offset = page.subtract(BigInteger.ONE).multiply(BigInteger.valueOf(size));
        var items = new ArrayList<Measurement>(size);
        if (offset.compareTo(BigInteger.valueOf(total)) < 0) {
            // The driver's skip helper accepts only int, while MongoDB supports a 64-bit offset.
            originals.aggregate(List.of(match(filter), sort(ascending("occurredAtSecond", "occurredAtNano", "recordId")),
                    new Document("$skip", offset.longValueExact()), limit(size)))
                    .map(MeasurementReads::measurement).into(items);
        }
        return new HistoryPage(cut, page, size, total, List.copyOf(items));
    }

    private static Bson visibleMeasurements(String chassis, String definition, Instant cut) {
        return and(eq("instanceId", chassis), eq("storageClass", OPERATIONAL),
                eq("original.definitionId", definition), lte("visibleAtMicros", micros(cut)),
                lte("receivedAtMicros", micros(cut)));
    }

    private Latest readAt(String chassis, Instant cut) {
        return latestWithin(chassis, null, cut);
    }

    private static Bson sessionFilter(String id) {
        return and(eq("original.schemaVersion", 2), eq("original.kind", "DATA"), eq("original.workSessionId", id));
    }

    Latest latestWithin(String chassis, String id, Instant cut) {
        var items = new ArrayList<LatestMeasurement>(DEFINITIONS.size());
        for (var definition : DEFINITIONS) {
            var visible = visibleMeasurements(chassis, definition, cut);
            var document = originals.find(id == null ? visible : and(visible, sessionFilter(id)))
                    .sort(descending("occurredAtSecond", "occurredAtNano", "recordId")).first();
            if (document != null) {
                var measurement = measurement(document);
                items.add(new LatestMeasurement(measurement,
                        thresholds.evaluate(definition, measurement.occurredAt(), cut)));
            }
        }
        return new Latest(cut, List.copyOf(items));
    }

    private State recover() {
        var document = stateCollection.find(eq("_id", STATE_ID)).first();
        if (document == null) {
            if (prepared) {
                throw unavailable();
            }
            var initial = new State(new ObjectId(), Long.MIN_VALUE, null, false);
            if (!stateCollection.insertOne(initial.document()).wasAcknowledged()) {
                throw unavailable();
            }
            return initial;
        }
        var state = State.read(document);
        // A late request from an uncertain prior write can match only its old revision.
        // This acknowledged CAS fences it before the state is used again.
        var fenced = save(state, state.floorMicros(), state.pending(), state.legacyComplete());
        return fenced.pending() == null ? fenced : complete(fenced);
    }

    private State publish(State state, Document original) {
        var receivedAt = ceilingMicros(Instant.parse(original.getString("receivedAt")));
        var position = Math.max(Math.incrementExact(state.floorMicros()),
                Math.max(micros(clock.instant()), receivedAt));
        var reservation = new Pending(original.getObjectId("_id"), position, null, false);
        return complete(save(state, position, reservation, state.legacyComplete()));
    }

    // Fence any timed-out write before inspecting the session's identity, bounds or activity.
    // The caller holds this monitor through validation and the durable reservation.
    State reconcileSessions() {
        if (!Thread.holdsLock(this)) {
            throw new IllegalStateException("Session writes require the publication lock");
        }
        prepare();
        return recover();
    }

    void publishSession(State validated, Document document, boolean pulse) {
        if (!Thread.holdsLock(this)) {
            throw new IllegalStateException("Session writes require the publication lock");
        }
        // Reserve against the revision seen before validation. Never adopt a different
        // writer's revision without checking identity, bounds and activity again.
        var received = ceilingMicros(Instant.parse(document.getString("receivedAt")));
        long position = Math.max(Math.incrementExact(validated.floorMicros()), Math.max(micros(clock.instant()), received));
        document.append("receivedAtMicros", received);
        if (pulse || OPERATIONAL.equals(document.getString("storageClass"))) {
            document.append("visibleAtMicros", position);
        }
        var pending = new Pending(new ObjectId(), position, document, pulse);
        complete(save(validated, position, pending, validated.legacyComplete()));
    }

    private void materialize(Pending pending) {
        var staged = pending.staged();
        var target = pending.pulse() ? activity : originals;
        // A concurrent v1 insert can win the same recordId. In that case fence that
        // winner without modifying its content. The caller recognizes the conflict.
        var key = pending.pulse() ? eq("_id", pending.originalId())
                : and(eq("instanceId", staged.getString("instanceId")), eq("recordId", staged.getString("recordId")));
        var insert = new Document(staged).append("_id", pending.originalId());
        var write = new Document("$setOnInsert", insert)
                .append("$set", new Document("durabilityFence", new ObjectId()));
        var result = target.updateOne(key, write, new UpdateOptions().upsert(true));
        if (!result.wasAcknowledged() || result.getUpsertedId() == null && result.getModifiedCount() != 1) {
            throw unavailable();
        }
    }

    private State complete(State state) {
        var pending = state.pending();
        if (pending.staged() != null) {
            materialize(pending);
            return save(state, state.floorMicros(), null, state.legacyComplete());
        }
        var original = originals.find(and(eq("_id", pending.originalId()), eq("storageClass", OPERATIONAL))).first();
        if (original == null) {
            throw unavailable();
        }
        var occurrence = Instant.parse(original.get("original", Document.class).getString("occurredAt"));
        var receivedAt = ceilingMicros(Instant.parse(original.getString("receivedAt")));
        if (receivedAt > pending.position()) {
            throw unavailable();
        }

        // Reapplying a reservation changes only its durability fence. A timeout
        // cannot move this document to a different point in the visibility order.
        requireModified(originals.updateOne(and(eq("_id", pending.originalId()),
                or(exists("visibleAtMicros", false), eq("visibleAtMicros", pending.position()))),
                combine(set("visibleAtMicros", pending.position()), set("receivedAtMicros", receivedAt),
                        set("occurredAtSecond", occurrence.getEpochSecond()), set("occurredAtNano", occurrence.getNano()),
                        set("durabilityFence", new ObjectId()))));
        return save(state, state.floorMicros(), null, state.legacyComplete());
    }

    private State save(State previous, long floor, Pending pending, boolean legacyComplete) {
        var next = new State(new ObjectId(), floor, pending, legacyComplete);
        requireModified(stateCollection.replaceOne(
                and(eq("_id", STATE_ID), eq("revision", previous.revision())), next.document()));
        return next;
    }

    private static void requireModified(UpdateResult result) {
        if (!result.wasAcknowledged() || result.getMatchedCount() != 1 || result.getModifiedCount() != 1) {
            throw unavailable();
        }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Measurement visibility could not be confirmed");
    }

    static long micros(Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), MICROS_PER_SECOND), instant.getNano() / 1000);
    }

    private static long ceilingMicros(Instant instant) {
        var micros = micros(instant);
        return instant.getNano() % 1000 == 0 ? micros : Math.incrementExact(micros);
    }

    private static Instant instant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                Math.floorMod(micros, MICROS_PER_SECOND) * 1000);
    }

    private static Measurement measurement(Document document) {
        var original = document.get("original", Document.class);
        var payload = original.get("payload", Document.class);
        var quality = DataRecord.Quality.valueOf(payload.getString("quality"));
        var value = quality == DataRecord.Quality.VALID ? new BigDecimal(payload.getString("value")) : null;
        return new Measurement(document.getString("recordId"), original.getString("definitionId"), value,
                payload.getString("unit"), quality, Instant.parse(original.getString("occurredAt")),
                Instant.parse(document.getString("receivedAt")),
                new HistoricalContext(document.get("context", Document.class).getString("sourceId"),
                        original.getString("appliedConfigVersion")));
    }

    record State(ObjectId revision, long floorMicros, Pending pending, boolean legacyComplete) {
        private Document document() {
            return new Document("_id", STATE_ID).append("revision", revision).append("floorMicros", floorMicros)
                    .append("pending", pending == null ? null : pending.document()).append("legacyComplete", legacyComplete);
        }

        private static State read(Document state) {
            return new State(state.getObjectId("revision"), state.getLong("floorMicros"),
                    Pending.read(state.get("pending", Document.class)), state.getBoolean("legacyComplete"));
        }
    }

    private record Pending(ObjectId originalId, long position, Document staged, boolean pulse) {
        private Document document() {
            var value = new Document("originalId", originalId).append("position", position);
            return staged == null ? value : value.append("staged", staged).append("pulse", pulse);
        }

        private static Pending read(Document pending) {
            return pending == null ? null : new Pending(pending.getObjectId("originalId"), pending.getLong("position"),
                    pending.get("staged", Document.class), pending.getBoolean("pulse", false));
        }
    }

    public static final class InvalidVisibilityCut extends IllegalArgumentException {
    }

    public static boolean supportsDefinition(String definitionId) {
        return definitionId != null && DEFINITIONS.contains(definitionId);
    }

    public record HistoryQuery(String chassis, String definitionId, Instant from, Instant to, BigInteger page, int size) {
        public HistoryQuery(String chassis, String definitionId, Instant from, Instant to, int page, int size) {
            this(chassis, definitionId, from, to, BigInteger.valueOf(page), size);
        }

        public HistoryQuery {
            if (!supportsDefinition(definitionId) || !from.isBefore(to) || page.signum() < 1 || size < 1 || size > 100) {
                throw new IllegalArgumentException("Invalid history query");
            }
        }
    }

    public record HistoryPage(Instant asOf, BigInteger page, int size, long total, List<Measurement> items) {
    }

    public record Latest(Instant asOf, List<LatestMeasurement> items) {
    }

    public record LatestMeasurement(Measurement measurement, Freshness freshness) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Measurement(String recordId, String definitionId, BigDecimal value, String unit,
            DataRecord.Quality quality, Instant occurredAt, Instant receivedAt, HistoricalContext context) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record HistoricalContext(String sourceId, String appliedConfigVersion) {
    }

    public enum Freshness {
        CURRENT, STALE, UNKNOWN
    }

    @ConfigurationProperties("pfc.records.freshness")
    record FreshnessThresholds(Duration rpm, Duration coolant) {
        FreshnessThresholds {
            if (rpm != null && !rpm.isPositive() || coolant != null && !coolant.isPositive()) {
                throw new IllegalArgumentException("Measurement freshness thresholds must be positive");
            }
        }

        Freshness evaluate(String definition, Instant occurredAt, Instant asOf) {
            var threshold = switch (definition) {
                case RPM -> rpm;
                case COOLANT -> coolant;
                default -> null;
            };
            if (threshold == null || occurredAt.isAfter(asOf)) {
                return Freshness.UNKNOWN;
            }
            return Duration.between(occurredAt, asOf).compareTo(threshold) < 0 ? Freshness.CURRENT : Freshness.STALE;
        }
    }
}
