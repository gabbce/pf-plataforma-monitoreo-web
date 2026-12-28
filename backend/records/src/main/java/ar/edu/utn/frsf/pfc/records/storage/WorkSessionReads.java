package ar.edu.utn.frsf.pfc.records.storage;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Component;

@Component
public final class WorkSessionReads {

    private final WorkSessionStore sessions;
    private final MeasurementReads measurements;

    public WorkSessionReads(WorkSessionStore sessions, MeasurementReads measurements) {
        this.sessions = sessions;
        this.measurements = measurements;
    }

    public SessionPage list(String chassis, Instant from, Instant to, BigInteger page, int size, Instant asOf) {
        validate(from, to, page, size);
        var cut = cut(asOf);
        var offset = page.subtract(BigInteger.ONE).multiply(BigInteger.valueOf(size));
        var items = new ArrayList<Summary>(size);
        long total = 0;
        boolean hasSuccessor = false;
        try (var cursor = sessions.cycles(chassis, cut).iterator()) {
            while (cursor.hasNext()) {
                var cycle = cursor.next();
                var session = sessions.project(chassis, cycle, hasSuccessor, cut);
                // Even a cycle outside the date filter closes all lower ordinals.
                hasSuccessor = true;
                var last = session.endedAt() == null ? cut : session.endedAt();
                if (from != null && (!cycle.first().isBefore(to) || last.isBefore(from))) {
                    continue;
                }
                if (items.size() < size && offset.compareTo(BigInteger.valueOf(total)) <= 0) {
                    items.add(Summary.of(session));
                }
                total++;
            }
        }
        return new SessionPage(cut, page, size, total, List.copyOf(items));
    }

    public Detail latest(String chassis, Instant asOf) {
        var cut = cut(asOf);
        return sessions.latestId(chassis, cut).map(id -> detail(chassis, id, cut))
                .orElseGet(() -> new Detail(cut, null));
    }

    public Detail detail(String chassis, String id, Instant asOf) {
        var cut = asOf == null ? measurements.issueCut() : asOf;
        var session = sessions.at(chassis, id, cut).orElseThrow(NotFound::new);
        return new Detail(cut, Summary.of(session));
    }

    public MeasurementReads.Latest measurements(String chassis, String id, Instant asOf) {
        var cut = existingSessionCut(chassis, id, asOf);
        return measurements.latestWithin(chassis, id, cut);
    }

    public MeasurementReads.HistoryPage history(String chassis, String id, String definitionId,
            Instant from, Instant to, BigInteger page, int size, Instant asOf) {
        validate(from, to, page, size);
        if (!MeasurementReads.supportsDefinition(definitionId)) {
            throw new InvalidQuery();
        }
        var cut = existingSessionCut(chassis, id, asOf);
        return measurements.sessionHistory(chassis, id, definitionId, from, to, page, size, cut);
    }

    private Instant existingSessionCut(String chassis, String id, Instant asOf) {
        var cut = cut(asOf);
        if (!sessions.contains(chassis, id, cut)) {
            throw new NotFound();
        }
        return cut;
    }

    private Instant cut(Instant asOf) {
        if (asOf == null) {
            return measurements.issueCut();
        }
        measurements.checkCut(asOf);
        return asOf;
    }

    private static void validate(Instant from, Instant to, BigInteger page, int size) {
        if ((from == null) != (to == null) || from != null && !from.isBefore(to)
                || page.signum() < 1 || size < 1 || size > 100) {
            throw new InvalidQuery();
        }
    }

    public static final class NotFound extends RuntimeException {
    }

    public static final class InvalidQuery extends IllegalArgumentException {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String workSessionId, WorkSessionStore.State status, Instant startedAt, Instant endedAt,
            Long durationSeconds) {
        static Summary of(WorkSessionStore.Session session) {
            return new Summary(session.workSessionId(), session.status(), session.startedAt(), session.endedAt(),
                    session.durationSeconds());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Detail(Instant asOf, Summary session) {
    }

    public record SessionPage(Instant asOf, BigInteger page, int size, long total, List<Summary> items) {
    }
}
