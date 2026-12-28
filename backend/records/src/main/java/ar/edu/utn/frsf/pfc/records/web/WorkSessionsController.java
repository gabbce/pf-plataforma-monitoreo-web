package ar.edu.utn.frsf.pfc.records.web;

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import jakarta.servlet.http.HttpServletRequest;

import ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads;
import ar.edu.utn.frsf.pfc.records.storage.WorkSessionReads;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.Problem;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.number;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.ok;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.optionalUtc;
import static ar.edu.utn.frsf.pfc.records.web.MachineRequests.parameter;

@RestController
@RequestMapping("/api/v1/machines/{chassis}/work-sessions")
class WorkSessionsController {

    private static final Set<String> CUT = Set.of("asOf");
    private static final Set<String> LIST = Set.of("asOf", "from", "to", "page", "size");
    private static final Set<String> HISTORY = Set.of("asOf", "from", "to", "page", "size", "definitionId");

    private final MachineRequests requests;
    private final WorkSessionReads sessions;

    WorkSessionsController(WebMachineAccessClient access, WorkSessionReads sessions) {
        this.requests = new MachineRequests(access);
        this.sessions = sessions;
    }

    @GetMapping
    ResponseEntity<?> list(@PathVariable String chassis, HttpServletRequest request) {
        return read(chassis, request, null, LIST,
                q -> sessions.list(chassis, q.from(), q.to(), q.page(), q.size(), q.asOf()));
    }

    @GetMapping("/latest")
    ResponseEntity<?> latest(@PathVariable String chassis, HttpServletRequest request) {
        return read(chassis, request, null, CUT, q -> sessions.latest(chassis, q.asOf()));
    }

    @GetMapping("/{workSessionId}")
    ResponseEntity<?> detail(@PathVariable String chassis, @PathVariable String workSessionId,
            HttpServletRequest request) {
        return read(chassis, request, workSessionId, CUT, q -> sessions.detail(chassis, q.id(), q.asOf()));
    }

    @GetMapping("/{workSessionId}/measurements/latest")
    ResponseEntity<?> measurements(@PathVariable String chassis, @PathVariable String workSessionId,
            HttpServletRequest request) {
        return read(chassis, request, workSessionId, CUT, q -> sessions.measurements(chassis, q.id(), q.asOf()));
    }

    @GetMapping("/{workSessionId}/measurements/history")
    ResponseEntity<?> history(@PathVariable String chassis, @PathVariable String workSessionId,
            HttpServletRequest request) {
        return read(chassis, request, workSessionId, HISTORY,
                q -> sessions.history(chassis, q.id(), q.definitionId(), q.from(), q.to(), q.page(), q.size(), q.asOf()));
    }

    private ResponseEntity<?> read(String chassis, HttpServletRequest request, String id, Set<String> allowed,
            Function<Query, Object> operation) {
        return requests.authorized(chassis, request, () -> {
            Query query;
            try {
                query = Query.parse(request, id, allowed);
            } catch (IllegalArgumentException | DateTimeException | ArithmeticException invalid) {
                return Problem.INVALID_REQUEST.response();
            }
            try {
                return ok(operation.apply(query));
            } catch (WorkSessionReads.InvalidQuery | MeasurementReads.InvalidVisibilityCut invalid) {
                return Problem.INVALID_REQUEST.response();
            } catch (WorkSessionReads.NotFound missing) {
                return Problem.WORK_SESSION_NOT_FOUND.response();
            }
        });
    }

    private record Query(String id, String definitionId, Instant from, Instant to, BigInteger page, int size,
            Instant asOf) {

        static Query parse(HttpServletRequest request, String id, Set<String> allowed) {
            if (!allowed.containsAll(request.getParameterMap().keySet())) {
                throw new IllegalArgumentException("Unexpected query parameter");
            }
            var canonical = id == null ? null : UUID.fromString(id).toString();
            if (id != null && !canonical.equalsIgnoreCase(id)) {
                throw new IllegalArgumentException("Invalid work session UUID");
            }
            var definition = parameter(request, "definitionId", "");
            if (allowed.contains("definitionId") && !MeasurementReads.supportsDefinition(definition)) {
                throw new IllegalArgumentException("Invalid measurement definition");
            }
            var from = optionalUtc(request, "from");
            var to = optionalUtc(request, "to");
            if (from == null ? to != null : to == null || !from.isBefore(to)) {
                throw new IllegalArgumentException("Invalid date range");
            }
            var page = number(parameter(request, "page", "1"));
            int size = number(parameter(request, "size", "20")).intValueExact();
            if (page.signum() < 1 || size < 1 || size > 100) {
                throw new IllegalArgumentException("Invalid pagination");
            }
            return new Query(canonical, definition, from, to, page, size, optionalUtc(request, "asOf"));
        }
    }
}
