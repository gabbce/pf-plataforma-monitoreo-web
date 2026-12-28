package ar.edu.utn.frsf.pfc.records.web;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import ar.edu.utn.frsf.pfc.records.station.WebMachineAccessClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

final class MachineRequests {

    private static final String SESSION_COOKIE = "PFC_SESSION";
    private static final Pattern SESSION_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Logger LOG = LoggerFactory.getLogger(MachineRequests.class);
    private static final Pattern UTC = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]+)?Z");
    private static final Pattern INTEGER = Pattern.compile("[0-9]+");

    private final WebMachineAccessClient access;

    MachineRequests(WebMachineAccessClient access) {
        this.access = access;
    }

    static Instant optionalUtc(HttpServletRequest request, String name) {
        var value = parameter(request, name, null);
        return value == null ? null : utc(value);
    }

    static String parameter(HttpServletRequest request, String name, String fallback) {
        var values = request.getParameterValues(name);
        if (values == null) {
            return fallback;
        }
        if (values.length != 1) {
            throw new IllegalArgumentException("Repeated query parameter");
        }
        return values[0];
    }

    static BigInteger number(String value) {
        if (!INTEGER.matcher(value).matches()) {
            throw new IllegalArgumentException("Expected an unsigned integer");
        }
        return new BigInteger(value);
    }

    static Instant utc(String value) {
        if (!UTC.matcher(value).matches()) {
            throw new IllegalArgumentException("Expected a UTC timestamp");
        }
        return LocalDateTime.parse(value.substring(0, value.length() - 1)).toInstant(ZoneOffset.UTC);
    }

    static ResponseEntity<?> ok(Object result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(result);
    }

    ResponseEntity<?> authorized(String chassis, HttpServletRequest request, Supplier<ResponseEntity<?>> read) {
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
            LOG.warn("Machine request failed");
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

    enum Problem {
        INVALID_REQUEST(HttpStatus.BAD_REQUEST, "Solicitud inválida"),
        WORK_SESSION_NOT_FOUND(HttpStatus.NOT_FOUND, "Sesión de trabajo no encontrada"),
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

        ResponseEntity<?> response() {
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
