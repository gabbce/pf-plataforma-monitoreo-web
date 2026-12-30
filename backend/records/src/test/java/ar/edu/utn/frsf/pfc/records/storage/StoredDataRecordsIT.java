package ar.edu.utn.frsf.pfc.records.storage;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ar.edu.utn.frsf.pfc.records.station.DataContextClient.Context;
import ar.edu.utn.frsf.pfc.records.station.DataContextClient.TimeValidity;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.Freshness;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.FreshnessThresholds;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.HistoryQuery;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.Measurement;
import ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Result;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.Activity;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.Original;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.State;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;

import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.ALREADY_STORED;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.CONFLICT;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.NOT_FOUND;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.RETRY;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.SESSION_CONFLICT;
import static ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.END;
import static ar.edu.utn.frsf.pfc.records.storage.WorkSessionStore.START;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.Status.STORED;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.StorageClass.OPERATIONAL;
import static ar.edu.utn.frsf.pfc.records.storage.StoredDataRecords.StorageClass.REVIEW;
import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Indexes.compoundIndex;
import static com.mongodb.client.model.Indexes.descending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class StoredDataRecordsIT {

    private static final String MONGO_IMAGE = "mongo:9.0.8-resolute@sha256:"
            + "1c2e2674ed3adde7edcfe83f7a7a5cbe0204521161d4199ab34e9ec3da2db5c4";
    private static final GenericContainer<?> MONGO = new GenericContainer<>(DockerImageName.parse(MONGO_IMAGE))
            .withExposedPorts(27017).withCommand("mongod", "--bind_ip_all", "--setParameter", "enableTestCommands=1");

    private static final Instant FIRST_RECEIPT = Instant.parse("2026-11-30T12:00:00.000000007Z");
    private static final Instant LATER_RECEIPT = FIRST_RECEIPT.plusSeconds(15);
    private static final Instant OCCURRENCE = Instant.parse("2026-01-15T12:00:00.123456789Z");
    private static final ConcurrentLinkedQueue<Write> WRITES = new ConcurrentLinkedQueue<>();
    private static final AtomicReference<PausedInsert> PAUSED_INSERT = new AtomicReference<>();

    private static MongoClient client;
    private static MongoCollection<Document> collection;
    private StoredDataRecords storage;

    @BeforeAll
    static void start() {
        MONGO.start();
        var uri = "mongodb://" + MONGO.getHost() + ":" + MONGO.getMappedPort(27017)
                + "/?timeoutMS=5000&retryWrites=false&retryReads=false";
        client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(uri))
                .addCommandListener(new CommandListener() {
                    @Override
                    public void commandStarted(CommandStartedEvent event) {
                        if (List.of("insert", "update").contains(event.getCommandName())) {
                            WRITES.add(new Write(event.getCommandName(), event.getCommand().getDocument("writeConcern")));
                        }
                        var pause = PAUSED_INSERT.get();
                        if (pause != null && event.getCommandName().equals("insert")
                                && event.getCommand().getString("insert").getValue()
                                        .equals(StoredDataRecords.COLLECTION)) {
                            pause.started().countDown();
                            try {
                                if (!pause.release().await(10, TimeUnit.SECONDS)) {
                                    throw new AssertionError("Timed out waiting for the visibility cut");
                                }
                            } catch (InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(failure);
                            }
                        }
                    }
                })
                .build());
        collection = client.getDatabase("records").getCollection(StoredDataRecords.COLLECTION);
        collection.createIndex(ascending("instanceId", "recordId"),
                new IndexOptions().unique(true).name("instance_record_unique"));
        collection.createIndex(compoundIndex(ascending("instanceId", "storageClass", "original.definitionId"),
                descending("occurredAtSecond", "occurredAtNano", "recordId")));
        client.getDatabase("records").createCollection(MeasurementReads.STATE_COLLECTION);
        client.getDatabase("records").getCollection(WorkSessionStore.ACTIVITY)
                .createIndex(ascending("instanceId", "workSessionId", "activitySequence"), new IndexOptions().unique(true));
    }

    @AfterAll
    static void stop() {
        try {
            if (client != null) {
                client.close();
            }
        } finally {
            MONGO.stop();
        }
    }

    @BeforeEach
    void prepareStorage() {
        collection.deleteMany(new Document());
        client.getDatabase("records").getCollection(WorkSessionStore.ACTIVITY).deleteMany(new Document());
        visibilityState().deleteMany(new Document());
        WRITES.clear();
        storage = storageAt(FIRST_RECEIPT);
    }

    @Test
    void preservesTheOriginalAndItsHistoricalContextAcrossEquivalentReplays() {
        var original = record("000123", "same-id", "0.00");
        assertThat(storage.recognize(original).status()).isEqualTo(NOT_FOUND);
        assertThat(storage.store(original, context("rpm-a"))).isEqualTo(new Result(STORED, OPERATIONAL, FIRST_RECEIPT));

        var first = stored("000123", "same-id");
        var envelope = first.get("original", Document.class);
        assertThat(envelope).containsEntry("instanceId", "000123").containsEntry("producerId", "station-a")
                .containsEntry("recordId", "same-id").containsEntry("schemaVersion", 1).containsEntry("kind", "DATA")
                .containsEntry("sequence", 42L).containsEntry("appliedConfigVersion", "config-a")
                .containsEntry("occurredAt", OCCURRENCE.toString());
        assertThat(envelope.get("payload", Document.class)).containsEntry("value", "0.00").containsEntry("quality", "VALID");
        assertThat(first.get("context", Document.class)).containsEntry("sourceId", "rpm-a");
        assertThat(storageAt(LATER_RECEIPT).store(record("000123", "same-id", "0"), context("rpm-b")))
                .isEqualTo(new Result(ALREADY_STORED, OPERATIONAL, FIRST_RECEIPT));

        var replayed = stored("000123", "same-id");
        assertThat(replayed.remove("durabilityFence")).isInstanceOf(ObjectId.class);
        assertThat(replayed).isEqualTo(first);
        var journaled = BsonDocument.parse("{w: 1, j: true}");
        assertThat(WRITES).containsExactly(new Write("insert", journaled), new Write("insert", journaled),
                new Write("update", journaled));
    }

    @Test
    void confinesConflictAndRecognitionToTheSameInstance() {
        var original = record("000123", "same-id", "1.234567890123456789012345678901234567890123");
        assertThat(storage.store(original, context("rpm-a")).status()).isEqualTo(STORED);
        var first = stored("000123", "same-id");

        assertThat(storage.recognize(record("000123", "same-id", "35")).status()).isEqualTo(CONFLICT);
        assertThat(storage.store(record("000123", "same-id", "36"), context("rpm-a")).status()).isEqualTo(CONFLICT);
        assertThat(storage.recognize(record("000124", "same-id", "35")).status()).isEqualTo(NOT_FOUND);
        assertThat(storage.store(record("000124", "same-id", "35"), context("rpm-b")).status()).isEqualTo(STORED);

        var afterConflict = stored("000123", "same-id");
        assertThat(afterConflict.remove("durabilityFence")).isInstanceOf(ObjectId.class);
        assertThat(afterConflict).isEqualTo(first);
        assertThat(first.getEmbedded(List.of("original", "payload", "value"), String.class))
                .isEqualTo("1.234567890123456789012345678901234567890123");
        assertThat(collection.countDocuments()).isEqualTo(2);
    }

    @Test
    void preservesReviewWithAnInvalidMarkOrNoMark() {
        assertThat(storage.store(review("marked", OCCURRENCE), context(null)))
                .isEqualTo(new Result(STORED, REVIEW, FIRST_RECEIPT));
        assertThat(storage.store(review("unmarked", null), context(null)))
                .isEqualTo(new Result(STORED, REVIEW, FIRST_RECEIPT));
        assertThat(stored("000123", "marked").get("original", Document.class))
                .containsEntry("timeValidity", "INVALID").containsEntry("occurredAt", OCCURRENCE.toString());
        var unmarked = stored("000123", "unmarked");
        assertThat(unmarked.get("original", Document.class)).containsEntry("occurredAt", null);
        assertThat(unmarked.get("context", Document.class)).containsEntry("sourceId", null);
        assertThat(unmarked.getEmbedded(List.of("original", "payload"), Document.class)).containsEntry("value", null);
        assertThat(storage.recognize(review("unmarked", null))).isEqualTo(new Result(ALREADY_STORED, REVIEW, FIRST_RECEIPT));
    }

    @Test
    void refusesToStoreAnOriginalWithAContradictoryCatalogSubsystem() {
        var original = record("000123", "wrong-subsystem", "0");
        var wrongContext = new Context("embolsadora", "engine.rpm", "drive", "NUMBER", "rpm", "rpm-a");

        assertThatThrownBy(() -> storage.store(original, wrongContext)).isInstanceOf(IllegalArgumentException.class);
        assertThat(collection.countDocuments()).isZero();
    }

    @Test
    void resolvesConcurrentInsertsWithOneWinner() throws Exception {
        var original = record("000123", "simultaneous", "8");
        var launch = new CountDownLatch(1);
        var calls = new ArrayList<Future<Result>>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 5; i++) {
                calls.add(workers.submit(() -> {
                    launch.await();
                    return storage.store(original, context("rpm-a"));
                }));
            }
            launch.countDown();

            var results = new ArrayList<StoredDataRecords.Status>();
            for (var call : calls) {
                var result = call.get(12, TimeUnit.SECONDS);
                assertThat(result.receivedAt()).isEqualTo(FIRST_RECEIPT);
                results.add(result.status());
            }
            assertThat(results).containsExactlyInAnyOrder(STORED, ALREADY_STORED, ALREADY_STORED,
                    ALREADY_STORED, ALREADY_STORED);
        }
        assertThat(collection.countDocuments()).isOne();
    }

    @Test
    void retriesAmbiguousInsertAndReplayAcknowledgements() {
        var original = record("000123", "uncertain", "10");
        withOneWriteConcernError("insert", () -> assertThat(storage.store(original, context("rpm-a")).status())
                .isEqualTo(RETRY));
        assertThat(stored("000123", "uncertain").getString("receivedAt")).isEqualTo(FIRST_RECEIPT.toString());

        var retrying = storageAt(LATER_RECEIPT);
        withOneWriteConcernError("update", () -> assertThat(retrying.recognize(original).status()).isEqualTo(RETRY));
        assertThat(retrying.recognize(original)).isEqualTo(new Result(ALREADY_STORED, OPERATIONAL, FIRST_RECEIPT));
        assertThat(collection.countDocuments()).isOne();
    }

    @Test
    void reportsAConflictOnlyAfterConfirmedDurabilityOfTheWinner() {
        var winner = record("000123", "competing", "10");
        var rival = record("000123", "competing", "11");
        withOneWriteConcernError("insert",
                () -> assertThat(storage.store(winner, context("rpm-a")).status()).isEqualTo(RETRY));
        var first = stored("000123", "competing");

        var retrying = storageAt(LATER_RECEIPT);
        withOneWriteConcernError("update", () -> assertThat(retrying.recognize(rival).status()).isEqualTo(RETRY));
        assertThat(retrying.recognize(rival).status()).isEqualTo(CONFLICT);

        var afterConflict = stored("000123", "competing");
        assertThat(afterConflict.remove("durabilityFence")).isInstanceOf(ObjectId.class);
        assertThat(afterConflict).isEqualTo(first);
    }

    @Test
    void boundsTheWaitForAReplayAcknowledgement() {
        var original = record("000123", "delayed-confirmation", "3");
        assertThat(storage.store(original, context("rpm-a")).status()).isEqualTo(STORED);
        var blocking = new Document("blockConnection", true).append("blockTimeMS", 6000);
        withOneFailure("update", blocking, () -> assertTimeout(Duration.ofSeconds(4),
                () -> assertThat(storage.recognize(original).status()).isEqualTo(RETRY)));
    }

    @Test
    void keepsAnEarlierReceiptOutOfACutWhileTheInsertIsInFlight() throws Exception {
        var clock = new MutableClock(LATER_RECEIPT);
        var readings = readings(clock);
        readings.prepare();
        var reading = record("000123", "in-flight", "19");
        var pause = new PausedInsert(new CountDownLatch(1), new CountDownLatch(1));
        PAUSED_INSERT.set(pause);

        Instant cut;
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var insertion = workers.submit(() -> {
                assertThat(storage.store(reading, context("rpm-a"))).isEqualTo(
                        new Result(STORED, OPERATIONAL, FIRST_RECEIPT));
                readings.confirmVisible(reading.instanceId(), reading.recordId());
            });
            try {
                assertThat(pause.started().await(5, TimeUnit.SECONDS)).isTrue();
                var before = readings.latest("000123");
                cut = before.asOf();
                assertThat(readings.historyAt(hour(1), cut).total()).isZero();
                assertThat(FIRST_RECEIPT).isBefore(cut);
                assertThat(before.items()).isEmpty();
            } finally {
                PAUSED_INSERT.set(null);
                pause.release().countDown();
            }
            insertion.get(10, TimeUnit.SECONDS);
        }

        clock.set(LATER_RECEIPT.plusSeconds(1));
        var restarted = readings(clock);
        assertThat(restarted.latestAt("000123", cut).items()).isEmpty();
        assertThat(restarted.historyAt(hour(1), cut).total()).isZero();
        assertThat(restarted.history(hour(1)).items()).extracting(Measurement::recordId).containsExactly("in-flight");
        assertThat(restarted.latest("000123").items()).singleElement()
                .satisfies(item -> assertThat(item.measurement().recordId()).isEqualTo("in-flight"));
    }

    @Test
    void doesNotIncludeAnOriginalVisibleInMongoBeforeItsDurabilityIsCertain() {
        var clock = new MutableClock(LATER_RECEIPT);
        var readings = readings(clock);
        readings.prepare();
        var reading = record("000123", "uncertain", "19");

        withOneWriteConcernError("insert",
                () -> assertThat(storage.store(reading, context("rpm-a")).status()).isEqualTo(RETRY));
        assertThat(stored("000123", "uncertain")).isNotNull();
        var old = readings.latest("000123");
        assertThat(old.items()).isEmpty();
        assertThat(storage.recognize(reading).status()).isEqualTo(ALREADY_STORED);
        readings.confirmVisible("000123", reading.recordId());

        clock.set(LATER_RECEIPT.plusSeconds(1));
        assertThat(readings.latestAt("000123", old.asOf()).items()).isEmpty();
        assertThat(readings.latest("000123").items()).singleElement()
                .satisfies(item -> assertThat(item.measurement().receivedAt()).isEqualTo(FIRST_RECEIPT));
    }

    @Test
    void recoversAnInterruptedPublicationWithoutMovingAnEarlierCutOrAcceptingAStaleWriter() {
        var clock = new MutableClock(LATER_RECEIPT);
        var readings = readings(clock);
        var old = readings.latest("000123");
        var reading = record("000123", "pending", "19");
        assertThat(storage.store(reading, context("rpm-a")).status()).isEqualTo(STORED);

        // A durable reservation can survive the process even before the marker is written.
        var state = visibilityState();
        var oldRevision = state.find().first().getObjectId("revision");
        var original = stored("000123", "pending");
        var position = LATER_RECEIPT.getEpochSecond() * 1_000_000 + 1;
        state.updateOne(eq("_id", "latest"), combine(set("floorMicros", position),
                set("pending", new Document("originalId", original.getObjectId("_id")).append("position", position))));
        withOneWriteConcernError("update",
                () -> assertThatThrownBy(() -> readings.latest("000123")).isInstanceOf(MongoException.class));

        clock.set(LATER_RECEIPT.plusSeconds(1));
        var restarted = readings(clock);
        assertThat(restarted.latestAt("000123", old.asOf())).isEqualTo(old);
        assertThat(restarted.latest("000123").items()).singleElement()
                .satisfies(item -> assertThat(item.measurement().recordId()).isEqualTo("pending"));
        assertThat(stored("000123", "pending").getLong("visibleAtMicros")).isEqualTo(position);
        assertThat(state.find().first().get("pending")).isNull();
        assertThat(state.updateOne(and(eq("_id", "latest"), eq("revision", oldRevision)),
                set("floorMicros", 0L)).getMatchedCount()).isZero();
    }

    @Test
    void returnsOnlyOperationalLatestValuesWithFullOccurrencePrecisionAndStoredContext() {
        var clock = new MutableClock(LATER_RECEIPT);
        var readings = readings(clock);
        var boundary = Instant.parse("2026-01-15T12:00:01Z");
        var fractional = boundary.plusNanos(1);
        var rpmSource = context("rpm-historical");

        assertThat(storage.store(measurement("whole-second", "engine.rpm", boundary, BigDecimal.TEN,
                DataRecord.Quality.VALID, "rpm"), rpmSource).status()).isEqualTo(STORED);
        assertThat(storage.store(measurement("tie-a", "engine.rpm", fractional, BigDecimal.ONE,
                DataRecord.Quality.VALID, "rpm"), rpmSource).status()).isEqualTo(STORED);
        assertThat(storage.store(measurement("tie-z", "engine.rpm", fractional, BigDecimal.ZERO,
                DataRecord.Quality.VALID, "rpm"), rpmSource).status()).isEqualTo(STORED);
        assertThat(storageAt(LATER_RECEIPT).store(measurement("late", "engine.rpm", boundary.minusNanos(1),
                BigDecimal.TEN, DataRecord.Quality.VALID, "rpm"), rpmSource).status()).isEqualTo(STORED);
        var coolantContext = new Context("embolsadora", "engine.coolant_temperature", "engine", "NUMBER", "°C",
                "coolant-historical");
        assertThat(storage.store(measurement("invalid", "engine.coolant_temperature", fractional, BigDecimal.TEN,
                DataRecord.Quality.INVALID, "°C"), coolantContext).status()).isEqualTo(STORED);
        assertThat(storage.store(review("review", boundary.plusSeconds(5)), context(null)).status()).isEqualTo(STORED);
        var original = stored("000123", "tie-z");

        // This collection predates the visibility metadata. Preparation leaves the originals intact.
        readings.prepare();
        clock.set(LATER_RECEIPT.plusSeconds(1));
        assertThat(readings.latest("000123").items()).satisfiesExactly(rpm -> {
            assertThat(rpm.freshness()).isEqualTo(MeasurementReads.Freshness.UNKNOWN);
            assertThat(rpm.measurement().recordId()).isEqualTo("tie-z");
            assertThat(rpm.measurement().value()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(rpm.measurement().occurredAt()).isEqualTo(fractional);
            assertThat(rpm.measurement().context()).isEqualTo(
                    new MeasurementReads.HistoricalContext("rpm-historical", "config-a"));
        }, coolant -> {
            assertThat(coolant.measurement().value()).isNull();
            assertThat(coolant.measurement().quality()).isEqualTo(DataRecord.Quality.INVALID);
        });
        var migrated = stored("000123", "tie-z");
        assertThat(migrated.entrySet()).containsAll(original.entrySet());
        assertThat(stored("000123", "review")).doesNotContainKey("visibleAtMicros");
        assertThat(readings.latest("000124").items()).isEmpty();
        assertThat(WRITES).allSatisfy(write -> assertThat(write.concern()).isEqualTo(
                BsonDocument.parse("{w: 1, j: true}")));
    }

    @Test
    void rejectsInvalidHistoryIntervalsDefinitionsAndPageBounds() {
        var end = OCCURRENCE.plusSeconds(1);
        for (var invalidEnd : List.of(OCCURRENCE, OCCURRENCE.minusNanos(1))) {
            assertThatThrownBy(() -> new HistoryQuery("000123", "engine.rpm", OCCURRENCE, invalidEnd, 1, 20))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new HistoryQuery("000123", "unknown", OCCURRENCE, end, 1, 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hour(0)).isInstanceOf(IllegalArgumentException.class);
        for (int size : List.of(0, 101)) {
            assertThatThrownBy(() -> new HistoryQuery("000123", "engine.rpm", OCCURRENCE, end, 1, size))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void filtersHistoryAtNanosecondBoundariesAndPreservesOriginalContext() {
        var from = OCCURRENCE;
        var to = from.plusNanos(3);
        var oldSource = context("rpm-old");
        assertThat(storage.store(measurement("before", "engine.rpm", from.minusNanos(1), BigDecimal.ONE,
                DataRecord.Quality.VALID, "rpm"), oldSource).status()).isEqualTo(STORED);
        var zero = record("000123", "zero", "0");
        assertThat(storage.store(zero, oldSource).status()).isEqualTo(STORED);
        assertThat(storageAt(LATER_RECEIPT).recognize(zero).status()).isEqualTo(ALREADY_STORED);
        var changed = new DataRecord(1, "000123", "tie-z", "station-a", 44L, "engine.rpm", "engine",
                to.minusNanos(1), TimeValidity.VALID, "config-b",
                new DataRecord.Payload(BigDecimal.ONE, "rpm", DataRecord.Quality.VALID));
        assertThat(storage.store(changed, context("rpm-new")).status()).isEqualTo(STORED);
        assertThat(storage.store(measurement("tie-a", "engine.rpm", to.minusNanos(1), BigDecimal.TEN,
                DataRecord.Quality.INVALID, "rpm"), oldSource).status()).isEqualTo(STORED);
        assertThat(storage.store(measurement("end", "engine.rpm", to, BigDecimal.ONE,
                DataRecord.Quality.VALID, "rpm"), oldSource).status()).isEqualTo(STORED);
        assertThat(storage.store(record("123", "other", "2"), oldSource).status()).isEqualTo(STORED);
        assertThat(storage.store(review("review", from), context(null)).storageClass()).isEqualTo(REVIEW);
        var coolant = new Context("embolsadora", "engine.coolant_temperature", "engine", "NUMBER", "°C", "temp");
        assertThat(storage.store(measurement("temp", "engine.coolant_temperature", from, BigDecimal.TEN,
                DataRecord.Quality.VALID, "°C"), coolant).status()).isEqualTo(STORED);

        var clock = new MutableClock(LATER_RECEIPT);
        var reads = readings(clock);
        reads.prepare();
        clock.set(LATER_RECEIPT.plusSeconds(1));
        var first = reads.history(new HistoryQuery("000123", "engine.rpm", from, to, 1, 2));
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.items()).containsExactly(
                new Measurement("zero", "engine.rpm", BigDecimal.ZERO, "rpm", DataRecord.Quality.VALID,
                        from, FIRST_RECEIPT, new MeasurementReads.HistoricalContext("rpm-old", "config-a")),
                new Measurement("tie-a", "engine.rpm", null, "rpm", DataRecord.Quality.INVALID,
                        to.minusNanos(1), FIRST_RECEIPT, new MeasurementReads.HistoricalContext("rpm-old", "config-a")));
        var second = reads.historyAt(new HistoryQuery("000123", "engine.rpm", from, to, 2, 2), first.asOf());
        assertThat(second.items()).singleElement().satisfies(item -> {
            assertThat(item.recordId()).isEqualTo("tie-z");
            assertThat(item.context()).isEqualTo(new MeasurementReads.HistoricalContext("rpm-new", "config-b"));
        });
        assertThat(reads.historyAt(new HistoryQuery("000123", "engine.coolant_temperature", from, to, 1, 20),
                first.asOf()).items()).extracting(Measurement::recordId).containsExactly("temp");
        var empty = reads.history(new HistoryQuery("000123", "engine.rpm", from.plusNanos(1), to.minusNanos(1), 1, 20));
        assertThat(empty.items()).isEmpty();
        assertThat(empty.total()).isZero();
    }

    @Test
    void keepsPagesStableAcrossLatePublicationAndRestart() {
        var clock = new MutableClock(LATER_RECEIPT);
        var reads = readings(clock);
        reads.prepare();
        for (int minute = 59; minute >= 0; minute--) {
            var sample = measurement("rpm-" + minute, "engine.rpm", OCCURRENCE.plusSeconds(60L * minute),
                    BigDecimal.valueOf(minute), DataRecord.Quality.VALID, "rpm");
            assertThat(storage.store(sample, context("rpm-a")).status()).isEqualTo(STORED);
            reads.confirmVisible("000123", sample.recordId());
        }
        var late = measurement("late", "engine.rpm", OCCURRENCE.plusSeconds(30), BigDecimal.TEN,
                DataRecord.Quality.VALID, "rpm");
        assertThat(storageAt(LATER_RECEIPT).store(late, context("rpm-a")).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(1));
        var first = reads.history(hour(1));
        assertThat(first.asOf()).isEqualTo(clock.instant().truncatedTo(ChronoUnit.MICROS));
        assertThat(first.total()).isEqualTo(60);
        reads.confirmVisible("000123", "late");
        clock.set(LATER_RECEIPT.plusSeconds(2));
        var restarted = readings(clock);
        assertThat(restarted.historyAt(hour(1), first.asOf())).isEqualTo(first);
        for (int page = 1; page <= 3; page++) {
            var result = restarted.historyAt(hour(page), first.asOf());
            assertThat(result.asOf()).isEqualTo(first.asOf());
            assertThat(result.total()).isEqualTo(60);
            assertThat(result.page()).isEqualTo(BigInteger.valueOf(page));
            assertThat(result.size()).isEqualTo(20);
            assertThat(result.items()).hasSize(20);
            for (int i = 0; i < 20; i++) {
                assertThat(result.items().get(i).recordId()).isEqualTo("rpm-" + ((page - 1) * 20 + i));
            }
        }
        for (int page : List.of(4, Integer.MAX_VALUE)) {
            var beyond = restarted.historyAt(hour(page), first.asOf());
            assertThat(beyond.items()).isEmpty();
            assertThat(beyond.total()).isEqualTo(60);
        }
        var huge = new HistoryQuery("000123", "engine.rpm", OCCURRENCE, OCCURRENCE.plusSeconds(3600),
                BigInteger.TEN.pow(30), 100);
        var outside = restarted.historyAt(huge, first.asOf());
        assertThat(outside.page()).isEqualTo(huge.page());
        assertThat(outside.total()).isEqualTo(60);
        assertThat(outside.items()).isEmpty();
        var latest = restarted.latest("000123");
        assertThat(latest.items().getFirst().measurement().recordId()).isEqualTo("rpm-59");
        var updated = restarted.historyAt(hour(1), latest.asOf());
        assertThat(updated.total()).isEqualTo(61);
        assertThat(updated.items().get(1).recordId()).isEqualTo("late");
        assertThatThrownBy(() -> restarted.historyAt(hour(1), clock.instant().plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final String A = "00000000-0000-4000-8000-000000000101";
    private static final String B = "00000000-0000-4000-8000-000000000102";

    private WorkSessionStore sessions(MeasurementReads reads, Clock clock) {
        return new WorkSessionStore(client.getDatabase("records"), reads, storage, clock,
                Duration.ofHours(1), Duration.ofMinutes(1), Duration.ofSeconds(10), Duration.ofMinutes(5));
    }

    private static Original event(String id, long seq, String type, Instant time, String cycle, long ordinal) {
        return Original.event("000123", id, "station-a", seq, type, time, TimeValidity.VALID, cycle, ordinal);
    }

    private static Original data(String id, long seq, Instant at, String cycle, long ordinal) {
        return Original.data(new DataRecord(2, "000123", id, "station-a", seq, "engine.rpm", "engine",
                at, TimeValidity.VALID, "config-a", new DataRecord.Payload(BigDecimal.ZERO, "rpm",
                DataRecord.Quality.VALID)), cycle, ordinal);
    }

    private static Activity pulse(String cycle, long ordinal, long sequence, Instant time) {
        return new Activity("000123", "station-a", cycle, ordinal, sequence, time);
    }

    @Test
    void reconcilesDelayedRecordsWithoutChangingPriorCutsOrInheritingLegacyValues() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var sessions = sessions(reads, clock);
        var historical = context("historical");
        assertThat(storage.store(record("000123", "legacy", "40"), historical).status()).isEqualTo(STORED);
        var first = event("start", 1, START, OCCURRENCE, A, 1);
        assertThat(sessions.store(first, null).status()).isEqualTo(STORED);
        var initial = OCCURRENCE.plusSeconds(15);
        var sample = data("rpm", 2, initial, A, 1);
        assertThat(sessions.store(sample, historical).status()).isEqualTo(STORED);
        assertThat(sessions.activity(pulse(A, 1, 1, clock.instant()), clock.instant())).isTrue();
        clock.set(FIRST_RECEIPT.plusSeconds(1));
        var activeCut = reads.issueCut();
        assertThat(sessions.at("000123", A, activeCut).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        assertThat(sessions.store(event("new", 5, START, OCCURRENCE.plusSeconds(60), B, 2), null).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var cut = reads.issueCut();
        var old = sessions.at("000123", A, cut).orElseThrow();
        assertThat(old.status()).isEqualTo(State.FINISHED);
        assertThat(old.endedAt()).isEqualTo(initial);
        assertThat(old.durationSeconds()).isEqualTo(15L);
        assertThat(sessions.at("000123", B, cut).orElseThrow().status()).isEqualTo(State.END_UNCONFIRMED);
        assertThat(sessions.at("123", A, cut)).isEmpty();
        assertThat(sessions.activity(pulse(A, 1, 2, LATER_RECEIPT), clock.instant())).isFalse();
        assertThat(sessions.store(sample, context("replacement")))
                .isEqualTo(new Result(ALREADY_STORED, OPERATIONAL, FIRST_RECEIPT));
        assertThat(stored("000123", "rpm").get("context", Document.class).getString("sourceId"))
                .isEqualTo("historical");
        assertThat(sessions.store(data("later", 3, OCCURRENCE.plusSeconds(25), A, 1), historical).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(1));
        var revised = reads.issueCut();
        assertThat(sessions.at("000123", A, revised).orElseThrow().durationSeconds()).isEqualTo(25L);
        var end = event("end", 4, END, OCCURRENCE.plusSeconds(30), A, 1);
        assertThat(sessions.store(end, null).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(2));
        var restarted = readings(clock);
        var reopened = sessions(restarted, clock);
        assertThat(reopened.at("000123", A, activeCut).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        assertThat(reopened.at("000123", A, cut)).contains(old);
        assertThat(reopened.at("000123", A, restarted.issueCut()).orElseThrow().durationSeconds()).isEqualTo(30L);
        assertThat(reopened.store(end, null).status()).isEqualTo(ALREADY_STORED);
        assertThat(reopened.store(data("outside", 6, OCCURRENCE.plusSeconds(31), A, 1), historical).status())
                .isEqualTo(SESSION_CONFLICT);
        assertThat(reads.historyAt(hour(1), cut).items()).extracting(Measurement::recordId)
                .containsExactly("legacy", "rpm");
    }

    @Test
    void acceptsPartialCyclesButRejectsInconsistentIdentityEventsAndBounds() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var sessions = sessions(reads, clock);
        var end = Instant.parse("2026-01-16T00:00:05Z");
        assertThat(sessions.store(event("end", 4, END, end, B, 2), null).status()).isEqualTo(STORED);
        assertThat(sessions.store(event("only-start", 1, START, end.minusSeconds(60), A, 1), null).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var cut = reads.issueCut();
        var partial = sessions.at("000123", B, cut).orElseThrow();
        assertThat(partial.startedAt()).isNull();
        assertThat(partial.durationSeconds()).isNull();
        assertThat(partial.status()).isEqualTo(State.FINISHED);
        var empty = sessions.at("000123", A, cut).orElseThrow();
        assertThat(empty.startedAt()).isEqualTo(empty.endedAt());
        assertThat(empty.durationSeconds()).isNull();
        assertThat(sessions.store(event("end", 4, END, end.plusSeconds(1), B, 2), null).status())
                .isEqualTo(CONFLICT);
        for (var invalid : List.of(event("other-end", 5, END, end, B, 2),
                event("changed", 5, START, end, B, 3), event("taken", 5, START, end, A, 2),
                event("reused-sequence", 1, START, end, B, 2),
                event("out-of-bounds", 2, START, end.plusNanos(1), B, 2))) {
            assertThat(sessions.store(invalid, null).status()).isEqualTo(SESSION_CONFLICT);
        }
        assertThat(sessions.store(data("at-end", 3, end, B, 2), context("rpm-a")).status()).isEqualTo(STORED);
        assertThat(sessions.store(event("start", 2, START, end.minusSeconds(10), B, 2), null).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(10));
        var queries = new WorkSessionReads(sessions, reads);
        var completed = queries.latest("000123", null);
        assertThat(completed.session().workSessionId()).isEqualTo(B);
        assertThat(completed.session().status()).isEqualTo(State.FINISHED);
        assertThat(completed.session().durationSeconds()).isEqualTo(10L);
        var midnight = end.truncatedTo(ChronoUnit.DAYS);
        for (var day : List.of(midnight.minus(1, ChronoUnit.DAYS), midnight)) {
            assertThat(queries.list("000123", day, day.plus(1, ChronoUnit.DAYS), BigInteger.ONE, 20, completed.asOf())
                    .items()).containsOnlyOnce(completed.session());
        }
        assertThat(sessions.at("000123", B, cut)).contains(partial);
        var page = queries.history("000123", B, "engine.rpm", null, null, BigInteger.ONE, 20, completed.asOf());
        assertThat(page.total()).isOne();
        assertThat(page.items()).singleElement().satisfies(sample -> {
            assertThat(sample.recordId()).isEqualTo("at-end");
            assertThat(sample.occurredAt()).isEqualTo(completed.session().endedAt());
        });
        assertThat(queries.measurements("000123", B, completed.asOf()).items())
                .extracting(MeasurementReads.LatestMeasurement::measurement).containsExactlyElementsOf(page.items());
        assertThat(sessions.activity(pulse(B, 2, 1, clock.instant()), clock.instant())).isFalse();
    }

    @Test
    void onlyFreshActivityCanRestoreTheLatestOpenCycleAndExpiryIsInclusive() {
        var base = FIRST_RECEIPT.truncatedTo(ChronoUnit.SECONDS);
        var clock = new MutableClock(base);
        var reads = readings(clock);
        var sessions = sessions(reads, clock);
        assertThat(sessions.activity(pulse(A, 1, 1, base), clock.instant())).isFalse();
        sessions.store(event("start", 1, START, OCCURRENCE, A, 1), null);
        assertThat(sessions.activity(pulse(A, 1, 2, base.minusSeconds(60)), clock.instant())).isTrue();
        assertThat(sessions.activity(pulse(A, 1, 3, base.minusSeconds(60).minusNanos(1)), clock.instant())).isFalse();
        assertThat(sessions.activity(pulse(A, 1, 3, base.plusSeconds(10).plusNanos(1)), clock.instant())).isFalse();
        clock.set(base.plusSeconds(3599));
        var early = reads.issueCut();
        assertThat(sessions.at("000123", A, early).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        assertThat(sessions.activity(pulse(A, 1, 2, clock.instant()), clock.instant())).isFalse();
        assertThat(sessions.activity(pulse(A, 1, 1, clock.instant()), clock.instant())).isFalse();
        sessions.store(data("pending", 2, OCCURRENCE.plusSeconds(1), A, 1), context("rpm-a"));
        var review = Original.event("000123", "invalid", "station-a", 3, START, null, TimeValidity.INVALID, B, 2);
        assertThat(sessions.store(review, null).storageClass()).isEqualTo(REVIEW);
        clock.set(base.plusSeconds(3600));
        var atExpiry = reads.issueCut();
        assertThat(sessions.at("000123", A, atExpiry).orElseThrow().status()).isEqualTo(State.END_UNCONFIRMED);
        assertThat(sessions.at("000123", B, atExpiry)).isEmpty();
        clock.set(base.plusSeconds(3601));
        var restarted = readings(clock);
        var resumed = sessions(restarted, clock);
        assertThat(resumed.at("000123", A, restarted.issueCut()).orElseThrow().status())
                .isEqualTo(State.END_UNCONFIRMED);
        assertThat(resumed.activity(pulse(A, 1, 4, clock.instant()), clock.instant())).isTrue();
        clock.set(base.plusSeconds(3602));
        assertThat(resumed.at("000123", A, restarted.issueCut()).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        assertThat(resumed.at("000123", A, atExpiry).orElseThrow().status()).isEqualTo(State.END_UNCONFIRMED);
        resumed.store(data("newer", 5, OCCURRENCE.plusSeconds(200), B, 2), context("rpm-a"));
        assertThat(resumed.activity(pulse(A, 1, 5, clock.instant()), clock.instant())).isFalse();
        assertThat(resumed.activity(pulse(B, 2, 1, clock.instant()), clock.instant())).isFalse();
        clock.set(base.plusSeconds(3603));
        assertThat(resumed.at("000123", A, restarted.issueCut()).orElseThrow().status()).isEqualTo(State.FINISHED);
    }

    @Test
    void serializesCompetingCyclesAndActivitySequences() throws Exception {
        var clock = new MutableClock(FIRST_RECEIPT);
        var sessions = sessions(readings(clock), clock);
        var a = event("start-a", 1, START, OCCURRENCE, A, 1);
        var b = event("start-b", 2, START, OCCURRENCE, B, 1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var left = pool.submit(() -> {
                gate.await();
                return sessions.store(a, null).status();
            });
            var right = pool.submit(() -> {
                gate.await();
                return sessions.store(b, null).status();
            });
            gate.countDown();
            var result = left.get(10, TimeUnit.SECONDS);
            assertThat(List.of(result, right.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(STORED, SESSION_CONFLICT);
            var winner = result == STORED ? a : b;
            assertThat(sessions.store(winner, null).status()).isEqualTo(ALREADY_STORED);
            var pulse = pulse(winner.workSessionId(), 1, 1, FIRST_RECEIPT);
            var first = pool.submit(() -> sessions.activity(pulse, clock.instant()));
            var second = pool.submit(() -> sessions.activity(pulse, clock.instant()));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(sessions(readings(clock), clock).activity(pulse, clock.instant())).isFalse();
        }
    }

    @Test
    void completesAnInterruptedReservationAndFencesAnUncertainPulseOnRestart() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var sessions = sessions(reads, clock);
        var prior = reads.issueCut();
        var start = event("start", 1, START, OCCURRENCE, A, 1);
        var failure = new Document("namespace", "records." + StoredDataRecords.COLLECTION).append("errorCode", 2);
        withOneFailure("update", failure, () -> assertThat(sessions.store(start, null).status()).isEqualTo(RETRY));
        assertThat(stored("000123", "start")).isNull();
        assertThat(visibilityState().find().first().get("pending")).isNotNull();
        clock.set(LATER_RECEIPT);
        var restarted = readings(clock);
        var recovered = sessions(restarted, clock);
        var beforePulse = restarted.issueCut();
        assertThat(recovered.at("000123", A, prior)).isEmpty();
        assertThat(recovered.store(start, null).status()).isEqualTo(ALREADY_STORED);
        assertThat(stored("000123", "start").getString("receivedAt")).isEqualTo(FIRST_RECEIPT.toString());

        var signal = pulse(A, 1, 1, LATER_RECEIPT);
        var uncertain = new Document("namespace", "records." + WorkSessionStore.ACTIVITY)
                .append("writeConcernError", new Document("code", 64).append("errmsg", "Unconfirmed pulse"));
        withOneFailure("update", uncertain, () -> assertThatThrownBy(() -> recovered.activity(signal, clock.instant()))
                .isInstanceOf(com.mongodb.MongoException.class));
        clock.set(LATER_RECEIPT.plusSeconds(1));
        var next = readings(clock);
        var resumed = sessions(next, clock);
        assertThat(resumed.activity(signal, clock.instant())).isFalse();
        assertThat(resumed.at("000123", A, beforePulse).orElseThrow().status()).isEqualTo(State.END_UNCONFIRMED);
        assertThat(resumed.at("000123", A, next.issueCut()).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        var signals = client.getDatabase("records").getCollection(WorkSessionStore.ACTIVITY);
        assertThat(signals.countDocuments()).isOne();
        assertThat(signals.find().first().getString("receivedAt")).isEqualTo(LATER_RECEIPT.toString());
    }

    @Test
    void aLegacyWinnerDuringV2PublicationPreservesTheOriginalAndReleasesTheReservation() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var prior = reads.issueCut();
        var sessions = sessions(reads, clock);
        var start = event("mixed", 1, START, OCCURRENCE, A, 1);
        var failure = new Document("namespace", "records." + StoredDataRecords.COLLECTION).append("errorCode", 2);
        withOneFailure("update", failure, () -> assertThat(sessions.store(start, null).status()).isEqualTo(RETRY));
        assertThat(visibilityState().find().first().get("pending")).isNotNull();
        var legacy = record("000123", "mixed", "41");
        assertThat(storage.store(legacy, context("rpm")).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var restarted = readings(clock);
        var recovered = sessions(restarted, clock);
        assertThat(recovered.store(start, null).status()).isEqualTo(CONFLICT);
        assertThat(visibilityState().find().first().get("pending")).isNull();
        assertThat(storage.store(legacy, context("rpm")).status()).isEqualTo(ALREADY_STORED);
        restarted.confirmVisible("000123", "mixed");
        clock.set(LATER_RECEIPT.plusSeconds(1));
        assertThat(recovered.at("000123", A, restarted.issueCut())).isEmpty();
        assertThat(recovered.at("000123", A, prior)).isEmpty();
        assertThat(stored("000123", "mixed").get("original", Document.class).getInteger("schemaVersion")).isOne();
    }

    @Test
    void enforcesTheJointTimingBudgetAndEvaluatesFreshnessBeforeTheStorageDelay() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        assertThatThrownBy(() -> new WorkSessionStore(client.getDatabase("records"), reads, storage, clock,
                Duration.ofSeconds(130), Duration.ofMinutes(1), Duration.ofSeconds(10), Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        var sessions = sessions(reads, clock);
        assertThat(sessions.store(event("start", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var received = FIRST_RECEIPT.plusSeconds(1);
        assertThat(sessions.activity(pulse(A, 1, 1, received.plusSeconds(11)), received)).isFalse();
        assertThat(sessions.activity(pulse(A, 1, 2, received.minusSeconds(60)), received)).isTrue();
        clock.set(received.plusSeconds(3600));
        // The issued cut is truncated to microseconds, seven nanoseconds before expiry.
        var lastActiveCut = reads.issueCut();
        assertThat(sessions.at("000123", A, lastActiveCut).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        clock.set(lastActiveCut.plus(1, ChronoUnit.MICROS));
        assertThat(sessions.at("000123", A, reads.issueCut()).orElseThrow().status())
                .isEqualTo(State.END_UNCONFIRMED);
    }

    @Test
    void rejectsPublicationIfAnotherWriterHasAdvancedTheValidatedRevision() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var first = readings(clock);
        var second = sessions(readings(clock), clock);
        synchronized (first) {
            var validated = first.reconcileSessions();
            assertThat(second.store(event("start", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
            var stale = new Document("receivedAt", FIRST_RECEIPT.toString());
            assertThatThrownBy(() -> first.publishSession(validated, stale, true))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(client.getDatabase("records").getCollection(WorkSessionStore.ACTIVITY).countDocuments()).isZero();
        assertThat(sessions(first, clock).store(event("other", 2, START, OCCURRENCE, B, 1), null).status())
                .isEqualTo(SESSION_CONFLICT);
    }

    @Test
    void delayedAuthorizationDoesNotMoveTheLastReceiptBackwardsOrLowerTheSequence() {
        var base = FIRST_RECEIPT.truncatedTo(ChronoUnit.SECONDS);
        var clock = new MutableClock(base);
        var reads = readings(clock);
        var sessions = sessions(reads, clock);
        assertThat(sessions.store(event("start", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        clock.set(base.plusSeconds(5));
        assertThat(sessions.activity(pulse(A, 1, 1, base), base.plusSeconds(3))).isTrue();
        assertThat(sessions.activity(pulse(A, 1, 2, base.plusSeconds(1)), base.plusSeconds(2))).isTrue();
        assertThat(sessions.activity(pulse(A, 1, 2, clock.instant()), clock.instant())).isFalse();
        clock.set(base.plusSeconds(3602));
        assertThat(sessions.at("000123", A, reads.issueCut()).orElseThrow().status()).isEqualTo(State.IN_PROGRESS);
        clock.set(base.plusSeconds(3603));
        assertThat(sessions.at("000123", A, reads.issueCut()).orElseThrow().status()).isEqualTo(State.END_UNCONFIRMED);
    }

    @Test
    void listsVisibleCyclesBeforeDateFilteringAndKeepsTheFirstKnownInstantSeparateFromStart() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        var midnight = Instant.parse("2026-01-16T00:00:00Z");
        var third = "00000000-0000-4000-8000-000000000103";
        var first = BigInteger.ONE;
        var before = queries.latest("000123", null);
        assertThat(before.session()).isNull();
        assertThat(queries.list("000123", null, null, first, 20, before.asOf()).items()).isEmpty();
        assertThat(store.store(event("start", 1, START, midnight.minusSeconds(30), A, 1), null).status())
                .isEqualTo(STORED);
        assertThat(store.store(data("last", 2, midnight, A, 1), context("rpm")).status()).isEqualTo(STORED);
        assertThat(store.store(event("open", 6, START, midnight.plusSeconds(60), third, 3), null).status())
                .isEqualTo(STORED);
        // The second cycle arrives last and has no start.
        assertThat(store.store(data("middle", 4, midnight.plusSeconds(10), B, 2), context("rpm")).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var latest = queries.latest("000123", null);
        var cut = latest.asOf();
        assertThat(latest.session().workSessionId()).isEqualTo(third);
        assertThat(latest.session().status()).isEqualTo(State.END_UNCONFIRMED);
        var page = queries.list("000123", null, null, first, 2, cut);
        assertThat(page.items()).containsExactly(latest.session(), queries.detail("000123", B, cut).session());
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.items().getLast().startedAt()).isNull();
        assertThat(page.items().getLast().endedAt()).isEqualTo(midnight.plusSeconds(10));
        assertThat(page.items().getLast().durationSeconds()).isNull();
        assertThat(queries.list("000123", null, null, BigInteger.TWO, 2, cut).items())
                .containsExactly(queries.detail("000123", A, cut).session());
        var outside = queries.list("000123", null, null, first.shiftLeft(90), 100, cut);
        assertThat(outside.total()).isEqualTo(3);
        assertThat(outside.items()).isEmpty();
        // Inclusive end, exclusive start, and a newer cycle entirely outside the filter.
        var filtered = queries.list("000123", midnight, midnight.plusSeconds(10), first, 1, cut);
        assertThat(filtered.total()).isOne();
        assertThat(filtered.items().getFirst().status()).isEqualTo(State.FINISHED);
        assertThat(filtered.items().getFirst().endedAt()).isEqualTo(midnight);
        assertThat(queries.list("000123", midnight.minusSeconds(1), midnight, first, 20, cut).total()).isOne();
        assertThat(queries.list("000123", midnight.plusNanos(1), midnight.plusSeconds(10), first, 20, cut)
                .items()).isEmpty();
        assertThat(queries.list("000123", cut, cut.plusSeconds(2), first, 20, cut).items())
                .containsExactly(latest.session());
        assertThat(queries.list("000123", cut.plusNanos(1), cut.plusSeconds(2), first, 20, cut).items()).isEmpty();
        assertThat(queries.latest("000123", before.asOf()).session()).isNull();
        assertThatThrownBy(() -> queries.detail("000123", A, before.asOf()))
                .isInstanceOf(WorkSessionReads.NotFound.class);
    }

    @Test
    void isolatesSessionsFromLegacyReviewOtherMachinesAndEmptyCycles() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        assertThat(storage.store(record("000123", "legacy", "71"), context("legacy")).status()).isEqualTo(STORED);
        var invalid = Original.event("000123", "review", "station-a", 3, START, OCCURRENCE,
                TimeValidity.INVALID, B, 2);
        assertThat(store.store(invalid, null).storageClass()).isEqualTo(REVIEW);
        clock.set(LATER_RECEIPT);
        var empty = queries.latest("000123", null);
        assertThat(empty.session()).isNull();
        assertThatThrownBy(() -> queries.measurements("000123", B, empty.asOf()))
                .isInstanceOf(WorkSessionReads.NotFound.class);
        assertThat(store.store(data("only", 1, OCCURRENCE, A, 1), context("a")).status()).isEqualTo(STORED);
        assertThat(store.store(event("off", 2, END, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(1));
        var finished = queries.latest("000123", null);
        assertThat(finished.session().status()).isEqualTo(State.FINISHED);
        assertThat(finished.session().startedAt()).isNull();
        assertThat(finished.session().durationSeconds()).isNull();
        assertThat(queries.history("000123", A, "engine.rpm", null, null, BigInteger.ONE, 20, finished.asOf())
                .items()).extracting(Measurement::recordId).containsExactly("only");
        assertThat(queries.history("000123", A, "engine.rpm", OCCURRENCE.minusNanos(1), OCCURRENCE,
                BigInteger.ONE, 20, finished.asOf()).items()).isEmpty();
        assertThat(store.store(event("no-data", 4, END, OCCURRENCE.plusSeconds(20), B, 2), null).status())
                .isEqualTo(STORED);
        clock.set(LATER_RECEIPT.plusSeconds(2));
        var latest = queries.latest("000123", null);
        assertThat(latest.session().workSessionId()).isEqualTo(B);
        assertThat(queries.measurements("000123", B, latest.asOf()).items()).isEmpty();
        assertThat(queries.history("000123", B, "engine.rpm", null, null, BigInteger.ONE, 20, latest.asOf())
                .items()).isEmpty();
        assertThatThrownBy(() -> queries.detail("123", A, latest.asOf())).isInstanceOf(WorkSessionReads.NotFound.class);
        assertThatThrownBy(() -> queries.measurements("123", A, latest.asOf()))
                .isInstanceOf(WorkSessionReads.NotFound.class);
        assertThatThrownBy(() -> queries.history("123", A, "engine.rpm", null, null, BigInteger.ONE, 20, latest.asOf()))
                .isInstanceOf(WorkSessionReads.NotFound.class);
    }

    @Test
    void evaluatesFreshnessFromOccurrenceAtTheRequestedCutForEachDefinition() {
        var time = FIRST_RECEIPT.truncatedTo(ChronoUnit.SECONDS);
        var clock = new MutableClock(time.plusSeconds(50));
        var thresholds = new FreshnessThresholds(Duration.ofMinutes(1), Duration.ofMinutes(2));
        var reads = new MeasurementReads(client.getDatabase("records"), clock, 2000, thresholds);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        var coolant = "engine.coolant_temperature";
        var temperature = new Context("embolsadora", coolant, "engine", "NUMBER", "°C", "sensor-b");
        assertThat(store.store(data("rpm", 1, time, A, 1), context("sensor-a")).status()).isEqualTo(STORED);
        var missing = Original.data(new DataRecord(2, "000123", "missing", "station-a", 2, coolant, "engine",
                time, TimeValidity.VALID, "config-b", new DataRecord.Payload(null, "°C", DataRecord.Quality.MISSING)),
                A, 1);
        assertThat(store.store(missing, temperature).status()).isEqualTo(STORED);
        var rpmDeadline = time.plusSeconds(60);
        var coolantDeadline = time.plusSeconds(120);
        clock.set(rpmDeadline.minus(1, ChronoUnit.MICROS));
        var first = queries.measurements("000123", A, null);
        assertThat(first.items()).extracting(MeasurementReads.LatestMeasurement::freshness)
                .containsExactly(Freshness.CURRENT, Freshness.CURRENT);

        clock.set(rpmDeadline);
        var latest = reads.latest("000123");
        assertThat(latest.items()).extracting(MeasurementReads.LatestMeasurement::freshness)
                .containsExactly(Freshness.STALE, Freshness.CURRENT);
        assertThat(latest.items().getLast().measurement().quality()).isEqualTo(DataRecord.Quality.MISSING);
        assertThat(queries.measurements("000123", A, latest.asOf())).isEqualTo(latest);
        for (var cut : List.of(rpmDeadline.plus(1, ChronoUnit.MICROS), coolantDeadline.minus(1, ChronoUnit.MICROS))) {
            clock.set(cut);
            assertThat(queries.measurements("000123", A, null).items()).isEqualTo(latest.items());
        }
        for (var cut : List.of(coolantDeadline, coolantDeadline.plus(1, ChronoUnit.MICROS))) {
            clock.set(cut);
            var expired = queries.measurements("000123", A, null);
            assertThat(expired.items()).extracting(MeasurementReads.LatestMeasurement::freshness)
                    .containsExactly(Freshness.STALE, Freshness.STALE);
            assertThat(expired.items().getLast().measurement()).isEqualTo(latest.items().getLast().measurement());
        }
        assertThat(queries.measurements("000123", A, first.asOf())).isEqualTo(first);
        var future = coolantDeadline.plusSeconds(10);
        assertThat(store.store(data("future", 3, future, A, 1), context("sensor-a")).status()).isEqualTo(STORED);
        clock.set(future.minusSeconds(1));
        var pending = queries.measurements("000123", A, null);
        assertThat(pending.items()).extracting(MeasurementReads.LatestMeasurement::freshness)
                .containsExactly(Freshness.UNKNOWN, Freshness.STALE);
        assertThat(pending.items().getFirst().measurement().occurredAt()).isEqualTo(future);
        clock.set(future);
        assertThat(queries.measurements("000123", A, null).items().getFirst().freshness()).isEqualTo(Freshness.CURRENT);
        assertThat(queries.measurements("000123", A, pending.asOf())).isEqualTo(pending);
    }

    @Test
    void freezesBothSeriesAndSessionStateAcrossDelayedDeliveryAndRestart() {
        var clock = new MutableClock(FIRST_RECEIPT.truncatedTo(ChronoUnit.SECONDS));
        var reads = readings(clock);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        var rpm = "engine.rpm";
        var coolant = "engine.coolant_temperature";
        var temperature = new Context("embolsadora", coolant, "engine", "NUMBER", "°C", "sensor-b");
        var time = OCCURRENCE.plusSeconds(10);
        var first = BigInteger.ONE;
        assertThat(store.store(event("started", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        assertThat(store.activity(pulse(A, 1, 1, clock.instant()), clock.instant())).isTrue();
        assertThat(store.store(data("rpm-b", 4, time, A, 1), context("sensor-a")).status()).isEqualTo(STORED);
        assertThat(store.store(data("rpm-a", 3, time, A, 1), context("sensor-a")).status()).isEqualTo(STORED);
        var sample = Original.data(new DataRecord(2, "000123", "coolant", "station-a", 5, coolant, "engine",
                time, TimeValidity.VALID, "config-b", new DataRecord.Payload(BigDecimal.TEN, "°C",
                DataRecord.Quality.VALID)), A, 1);
        assertThat(store.store(sample, temperature).status()).isEqualTo(STORED);
        clock.set(clock.instant().plusSeconds(1));
        var active = queries.latest("000123", null);
        var cut = active.asOf();
        assertThat(active.session().status()).isEqualTo(State.IN_PROGRESS);
        var summary = queries.measurements("000123", A, cut);
        assertThat(summary.items().getFirst().measurement().recordId()).isEqualTo("rpm-b");
        assertThat(summary.items().getFirst().measurement().value()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(queries.history("000123", A, rpm, null, null, first, 1, cut).items().getFirst().recordId())
                .isEqualTo("rpm-a");

        // The power loss never produced a shutdown event. Silence alone does not close the cycle.
        clock.set(cut.plusSeconds(3599));
        var expired = queries.detail("000123", A, null);
        assertThat(expired.session().status()).isEqualTo(State.END_UNCONFIRMED);
        assertThat(expired.session().endedAt()).isNull();
        assertThat(store.store(event("next", 8, START, time.plusSeconds(50), B, 2), null).status()).isEqualTo(STORED);
        clock.set(clock.instant().plusSeconds(1));
        var implicit = queries.detail("000123", A, null);
        assertThat(implicit.session().endedAt()).isEqualTo(time);
        assertThat(implicit.session().status()).isEqualTo(State.FINISHED);
        var late = time.plusNanos(1);
        var earlier = Original.data(new DataRecord(2, "000123", "earlier", "station-a", 2, rpm, "engine",
                OCCURRENCE, TimeValidity.VALID, "config-old", new DataRecord.Payload(BigDecimal.ONE, "rpm",
                DataRecord.Quality.VALID)), A, 1);
        assertThat(store.store(earlier, context("sensor-old")).status()).isEqualTo(STORED);
        var missing = Original.data(new DataRecord(2, "000123", "missing", "station-a", 6, coolant, "engine",
                late, TimeValidity.VALID, "config-b", new DataRecord.Payload(null, "°C",
                DataRecord.Quality.MISSING)), A, 1);
        assertThat(store.store(missing, temperature).status()).isEqualTo(STORED);
        assertThat(store.store(event("shutdown", 7, END, time.plusSeconds(30), A, 1), null).status()).isEqualTo(STORED);
        clock.set(clock.instant().plusSeconds(1));
        var restarted = readings(clock);
        var now = new WorkSessionReads(sessions(restarted, clock), restarted);
        assertThat(now.latest("000123", cut)).isEqualTo(active);
        assertThat(now.detail("000123", A, expired.asOf())).isEqualTo(expired);
        assertThat(now.detail("000123", A, implicit.asOf())).isEqualTo(implicit);
        assertThat(now.measurements("000123", A, cut)).isEqualTo(summary);
        var page = now.history("000123", A, rpm, null, null, BigInteger.TWO, 1, cut);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().getFirst().recordId()).isEqualTo("rpm-b");
        assertThat(now.history("000123", A, coolant, null, null, first, 20, cut).total()).isOne();
        var corrected = now.detail("000123", A, null);
        assertThat(corrected.session().durationSeconds()).isEqualTo(40);
        assertThat(now.latest("000123", corrected.asOf()).session().workSessionId()).isEqualTo(B);
        var history = now.history("000123", A, rpm, OCCURRENCE, late, first, 20, corrected.asOf()).items();
        assertThat(history).extracting(Measurement::recordId).containsExactly("earlier", "rpm-a", "rpm-b");
        assertThat(history.getFirst().receivedAt()).isAfter(history.getLast().receivedAt());
        assertThat(history.getFirst().context())
                .isEqualTo(new MeasurementReads.HistoricalContext("sensor-old", "config-old"));
        assertThat(history.getLast().context())
                .isEqualTo(new MeasurementReads.HistoricalContext("sensor-a", "config-a"));
        var current = now.measurements("000123", A, corrected.asOf()).items();
        assertThat(current.getFirst().measurement()).isEqualTo(summary.items().getFirst().measurement());
        var last = current.getLast().measurement();
        assertThat(last.quality()).isEqualTo(DataRecord.Quality.MISSING);
        assertThat(last.value()).isNull();
        assertThat(last.context().sourceId()).isEqualTo("sensor-b");
        assertThat(last.context().appliedConfigVersion()).isEqualTo("config-b");
        assertThat(now.history("000123", A, coolant, late, late.plusNanos(1), first, 20, corrected.asOf()).items())
                .containsExactly(last);
        assertThatThrownBy(() -> now.latest("000123", corrected.asOf().plusSeconds(1)))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
    }

    @Test
    void rejectsFutureCutsEvenForAnExistingDetailAndAHiddenSession() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        assertThat(store.store(event("start", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var future = queries.latest("000123", null).asOf().plusSeconds(1);
        assertThatThrownBy(() -> queries.detail("000123", A, future))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
        assertThatThrownBy(() -> queries.detail("000123", B, future))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
        assertThatThrownBy(() -> queries.list("000123", null, null, BigInteger.ONE, 20, future))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
        assertThatThrownBy(() -> queries.measurements("000123", A, future))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
        assertThatThrownBy(() -> queries.history("000123", A, "engine.rpm", null, null, BigInteger.ONE, 20, future))
                .isInstanceOf(MeasurementReads.InvalidVisibilityCut.class);
    }

    @Test
    void scopesIdenticalCycleIdsByLiteralChassisAcrossAllQueries() {
        var clock = new MutableClock(FIRST_RECEIPT);
        var reads = readings(clock);
        var store = sessions(reads, clock);
        var queries = new WorkSessionReads(store, reads);
        assertThat(store.store(event("start", 1, START, OCCURRENCE, A, 1), null).status()).isEqualTo(STORED);
        var other = Original.data(new DataRecord(2, "123", "other", "station-b", 1, "engine.rpm", "engine",
                OCCURRENCE, TimeValidity.VALID, "config-b", new DataRecord.Payload(BigDecimal.ONE, "rpm",
                DataRecord.Quality.VALID)), A, 8);
        assertThat(store.store(other, context("other-sensor")).status()).isEqualTo(STORED);
        clock.set(LATER_RECEIPT);
        var latest = queries.latest("000123", null);
        var cut = latest.asOf();
        assertThat(latest.session().status()).isEqualTo(State.END_UNCONFIRMED);
        assertThat(queries.list("000123", null, null, BigInteger.ONE, 20, cut).items()).containsExactly(latest.session());
        assertThat(queries.detail("123", A, cut).session().startedAt()).isNull();
        assertThat(queries.measurements("000123", A, cut).items()).isEmpty();
        assertThat(queries.history("000123", A, "engine.rpm", null, null, BigInteger.ONE, 20, cut).items()).isEmpty();
        assertThat(queries.history("123", A, "engine.rpm", null, null, BigInteger.ONE, 20, cut).items())
                .extracting(Measurement::recordId).containsExactly("other");
    }

    private static HistoryQuery hour(int page) {
        return new HistoryQuery("000123", "engine.rpm", OCCURRENCE, OCCURRENCE.plusSeconds(3600), page, 20);
    }

    private static void withOneWriteConcernError(String command, Runnable operation) {
        var error = new Document("writeConcernError",
                new Document("code", 64).append("errmsg", "Simulated uncertain acknowledgement"));
        withOneFailure(command, error, operation);
    }

    private static void withOneFailure(String command, Document failure, Runnable operation) {
        var admin = client.getDatabase("admin");
        admin.runCommand(new Document("configureFailPoint", "failCommand").append("mode", new Document("times", 1))
                .append("data", failure.append("failCommands", List.of(command))));
        try {
            operation.run();
        } finally {
            admin.runCommand(new Document("configureFailPoint", "failCommand").append("mode", "off"));
        }
    }

    private static StoredDataRecords storageAt(Instant instant) {
        return new StoredDataRecords(collection, Clock.fixed(instant, ZoneOffset.UTC), 2000);
    }

    private static MeasurementReads readings(Clock clock) {
        return new MeasurementReads(client.getDatabase("records"), clock, 2000, new FreshnessThresholds(null, null));
    }

    private static MongoCollection<Document> visibilityState() {
        return client.getDatabase("records").getCollection(MeasurementReads.STATE_COLLECTION)
                .withWriteConcern(WriteConcern.W1.withJournal(true));
    }

    private static Document stored(String instance, String recordId) {
        return collection.find(and(eq("instanceId", instance), eq("recordId", recordId))).first();
    }

    private static Context context(String sourceId) {
        return new Context("embolsadora", "engine.rpm", "engine", "NUMBER", "rpm", sourceId);
    }

    private static DataRecord record(String instance, String id, String number) {
        return new DataRecord(1, instance, id, "station-a", 42L, "engine.rpm", "engine", OCCURRENCE,
                TimeValidity.VALID, "config-a",
                new DataRecord.Payload(new BigDecimal(number), "rpm", DataRecord.Quality.VALID));
    }

    private static DataRecord review(String id, Instant mark) {
        return new DataRecord(1, "000123", id, "station-a", 43L, "engine.rpm", "engine", mark,
                TimeValidity.INVALID, null, new DataRecord.Payload(null, "rpm", DataRecord.Quality.MISSING));
    }

    private static DataRecord measurement(String id, String definition, Instant occurrence, BigDecimal number,
            DataRecord.Quality quality, String unit) {
        return new DataRecord(1, "000123", id, "station-a", 1L, definition, "engine", occurrence,
                TimeValidity.VALID, "config-a", new DataRecord.Payload(number, unit, quality));
    }

    private record PausedInsert(CountDownLatch started, CountDownLatch release) {
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant;

        private MutableClock(Instant initial) {
            this.instant = new AtomicReference<>(initial);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }

        private void set(Instant value) {
            instant.set(value);
        }
    }

    private record Write(String command, BsonDocument concern) {
    }
}
