package ar.edu.utn.frsf.pfc.records.web;

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads;
import ar.edu.utn.frsf.pfc.records.storage.MeasurementReads.HistoryQuery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MeasurementsController {

    private static final String SESSION_COOKIE = "PFC_SESSION";
    private static final Pattern SESSION_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Logger LOG = LoggerFactory.getLogger(MeasurementsController.class);
    private static final Pattern UTC = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]+)?Z");
    private static final Pattern INTEGER = Pattern.compile("[0-9]+");

    private final WebMachineAccessClient access;
    private final MeasurementReads measurements;

    MeasurementsController(WebMachineAccessClient access, MeasurementReads measurements) {
        this.access = access;
        this.measurements = measurements;
    }

    @GetMapping("/api/v1/machines/{chassis}/measurements/latest")
    ResponseEntity<?> latest(@PathVariable String chassis, HttpServletRequest request) {
        return authorized(chassis, request, () -> ok(measurements.latest(chassis)));
    }

    @GetMapping("/api/v1/machines/{chassis}/measurements/history")
    ResponseEntity<?> history(@PathVariable String chassis, HttpServletRequest request) {
        return authorized(chassis, request, () -> readHistory(chassis, request));
    }

    private ResponseEntity<?> readHistory(String chassis, HttpServletRequest request) {
        HistoryQuery query;
        Instant asOf;
        try {
            query = new HistoryQuery(chassis, parameter(request, "definitionId", ""),
                    utc(parameter(request, "from", "")), utc(parameter(request, "to", "")),
                    number(parameter(request, "page", "1")), number(parameter(request, "size", "20")).intValueExact());
            var cut = parameter(request, "asOf", null);
            asOf = cut == null ? null : utc(cut);
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException invalid) {
            return Problem.INVALID_HISTORY_QUERY.response();
        }
        try {
            return ok(asOf == null ? measurements.history(query) : measurements.historyAt(query, asOf));
        } catch (MeasurementReads.InvalidVisibilityCut invalid) {
            return Problem.INVALID_HISTORY_QUERY.response();
        }
    }

    private static String parameter(HttpServletRequest request, String name, String fallback) {
        var values = request.getParameterValues(name);
        if (values == null) {
            return fallback;
        }
        if (values.length != 1) {
            throw new IllegalArgumentException("Repeated query parameter");
        }
        return values[0];
    }

    private static BigInteger number(String value) {
        if (!INTEGER.matcher(value).matches()) {
            throw new IllegalArgumentException("Expected an unsigned integer");
        }
        return new BigInteger(value);
    }

    private static Instant utc(String value) {
        if (!UTC.matcher(value).matches()) {
            throw new IllegalArgumentException("Expected a UTC timestamp");
        }
        return LocalDateTime.parse(value.substring(0, value.length() - 1)).toInstant(ZoneOffset.UTC);
    }

    private static ResponseEntity<?> ok(Object result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(result);
    }

    private ResponseEntity<?> authorized(String chassis, HttpServletRequest request, Supplier<ResponseEntity<?>> read) {
        var token = sessionToken(request);
        if (token == null) {
            return Problem.SESSION_REQUIRED.response();
        }
        try {
            return switch (access.check(chassis, token)) {
                case ALLOWED -> read.get();
                case SESSION_REQUIRED -> Problem.SESSION_REQUIRED.response();
                case ACCESS_DENIED -> Problem.ACCESS_DENIED.response();
                case UNAVAILABLE -> Problem.SERVER_ERROR.response();
            };
        } catch (RuntimeException failure) {
            LOG.warn("Measurements request failed");
            return Problem.SERVER_ERROR.response();
        }
    }

    private static String sessionToken(HttpServletRequest request) {
        var cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String token = null;
        for (var cookie : cookies) {
            if (SESSION_COOKIE.equals(cookie.getName())) {
                if (token != null || cookie.getValue() == null || !SESSION_FORMAT.matcher(cookie.getValue()).matches()) {
                    return null;
                }
                token = cookie.getValue();
            }
        }
        return token;
    }

    private enum Problem {
        INVALID_HISTORY_QUERY(HttpStatus.BAD_REQUEST, "Consulta histórica inválida"),
        SESSION_REQUIRED(HttpStatus.UNAUTHORIZED, "Se requiere iniciar sesión"),
        ACCESS_DENIED(HttpStatus.FORBIDDEN, "Acceso denegado"),
        SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "No se pudo completar la operación");

        private final HttpStatus status;
        private final String title;

        Problem(HttpStatus status, String title) {
            this.status = status;
            this.title = title;
        }

        private ResponseEntity<ProblemBody> response() {
            var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON);
            if (status == HttpStatus.UNAUTHORIZED) {
                response.header(HttpHeaders.WWW_AUTHENTICATE, "Session realm=\"PFC\"");
            }
            return response.body(new ProblemBody("about:blank", title, status.value(), name()));
        }
    }

    private record ProblemBody(String type, String title, int status, String code) {
    }
}
