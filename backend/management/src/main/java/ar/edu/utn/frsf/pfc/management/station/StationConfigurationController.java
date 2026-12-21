package ar.edu.utn.frsf.pfc.management.station;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.Set;

import ar.edu.utn.frsf.pfc.management.station.StationConfigurationService.Report;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@RestController
class StationConfigurationController {

    private static final int MAX_BODY_BYTES = 4096;
    private static final Set<String> FIELDS = Set.of("instanceId", "producerId", "resultId", "configVersion",
            "result", "appliedConfigVersion", "reason", "reportedAt");

    private final StationConfigurationService service;
    private final ObjectReader json;

    StationConfigurationController(StationConfigurationService service, JsonMapper json) {
        this.service = service;
        this.json = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    @GetMapping("/integration/v1/configuration")
    ResponseEntity<?> current(HttpServletRequest request) {
        var token = bearer(request);
        if (token == null) {
            return unauthorized();
        }
        var instance = request.getParameterValues("instanceId");
        var producer = request.getParameterValues("producerId");
        if (instance == null || instance.length != 1 || instance[0].isBlank()
                || producer == null || producer.length != 1 || producer[0].isBlank()) {
            return empty(HttpStatus.BAD_REQUEST);
        }
        var configuration = service.current(instance[0], producer[0], token);
        if (configuration.isEmpty()) {
            return empty(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(configuration.get());
    }

    @PostMapping("/integration/v1/configuration-results")
    ResponseEntity<Void> report(HttpServletRequest request) {
        var token = bearer(request);
        if (token == null) {
            return unauthorized();
        }
        Report report;
        try {
            if (request.getContentType() == null
                    || !MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(request.getContentType()))) {
                return empty(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
            }
            var body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                return empty(HttpStatus.CONTENT_TOO_LARGE);
            }
            report = parse(json.readTree(body));
        } catch (IOException | JacksonException | IllegalArgumentException | DateTimeException invalid) {
            return empty(HttpStatus.BAD_REQUEST);
        }
        return empty(service.report(report, token) ? HttpStatus.NO_CONTENT : HttpStatus.CONFLICT);
    }

    private static Report parse(JsonNode node) {
        if (node == null || !node.isObject() || !FIELDS.containsAll(node.propertyNames())) {
            throw new IllegalArgumentException();
        }
        var result = text(node, "result", true);
        var version = text(node, "configVersion", true);
        var applied = text(node, "appliedConfigVersion", false);
        var reason = text(node, "reason", false);
        var valid = switch (result) {
            case "APPLIED" -> version.equals(applied) && reason == null;
            case "REJECTED" -> !version.equals(applied) && reason != null;
            default -> false;
        };
        var timestamp = text(node, "reportedAt", false);
        var reportedAt = timestamp == null ? null : OffsetDateTime.parse(timestamp);
        if (!valid || (reportedAt != null && (!timestamp.endsWith("Z") || reportedAt.getNano() % 1000 != 0
                || reportedAt.getYear() < 1 || reportedAt.getYear() > 9999))) {
            throw new IllegalArgumentException();
        }
        return new Report(text(node, "instanceId", true), text(node, "producerId", true),
                text(node, "resultId", true), version, result, applied, reason, reportedAt);
    }

    private static String text(JsonNode node, String field, boolean required) {
        var value = node.path(field);
        if (!required && (value.isMissingNode() || value.isNull())) {
            return null;
        }
        if (!value.isString() || value.stringValue().isBlank() || value.stringValue().indexOf('\0') >= 0) {
            throw new IllegalArgumentException();
        }
        return value.stringValue();
    }

    private static byte[] bearer(HttpServletRequest request) {
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (!headers.hasMoreElements()) {
            return null;
        }
        var header = headers.nextElement();
        if (headers.hasMoreElements() || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        var token = header.substring(7).getBytes(StandardCharsets.US_ASCII);
        return StationToken.isValid(token) ? token : null;
    }

    private static ResponseEntity<Void> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Void> forbidden() {
        return empty(HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Void> unavailable() {
        return empty(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private static ResponseEntity<Void> empty(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }
}
