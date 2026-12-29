package ar.edu.utn.frsf.pfc.management.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(WebCookies.API + "/auth")
class WebAccessController {

    private final WebSessions sessions;

    WebAccessController(WebSessions sessions) {
        this.sessions = sessions;
    }

    @GetMapping(path = "/csrf", produces = MediaType.APPLICATION_JSON_VALUE)
    CsrfResponse csrf(@RequestAttribute("org.springframework.security.web.csrf.CsrfToken") CsrfToken csrf,
            HttpServletRequest request) {
        if (request.getParameterValues("purpose") != null && !isLogoutPurpose(request)) {
            throw WebProblem.INVALID_REQUEST.failure();
        }
        return new CsrfResponse(csrf.getToken());
    }

    static boolean isLogoutPurpose(HttpServletRequest request) {
        var purposes = request.getParameterValues("purpose");
        return purposes != null && purposes.length == 1 && "logout".equals(purposes[0]);
    }

    @PostMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void login(@RequestBody JsonNode body, HttpServletRequest request, HttpServletResponse response) {
        var contentType = MediaType.parseMediaType(request.getContentType());
        var remember = body.has("rememberMe");
        if (!MediaType.APPLICATION_JSON.includes(contentType) || !body.isObject()
                || body.size() != (remember ? 3 : 2) || (remember && !body.get("rememberMe").isBoolean())) {
            throw WebProblem.INVALID_REQUEST.failure();
        }
        var identifier = requiredString(body.path("identifier"));
        var password = requiredString(body.path("password"));
        sessions.login(identifier, password, remember && body.get("rememberMe").booleanValue(), request)
                .writeCookies(response);
    }

    @GetMapping("/session")
    WebSessions.Status status(@RequestAttribute(WebSessions.CURRENT_SESSION) WebSessions.Session session) {
        return session.status();
    }

    @PostMapping("/session/activity")
    WebSessions.Status activity(@RequestAttribute(WebSessions.CURRENT_SESSION) WebSessions.Session session) {
        return sessions.activity(session);
    }

    @PostMapping("/session/restore")
    WebSessions.Status restore(HttpServletRequest request, HttpServletResponse response) {
        var result = sessions.restore(request);
        result.writeCookies(response);
        return result.status();
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@RequestAttribute(WebSessions.CURRENT_SESSION) WebSessions.Session session,
            HttpServletResponse response) {
        sessions.logout(session);
        WebCookies.clear(response, WebCookies.SESSION);
        WebCookies.clear(response, WebCookies.REMEMBER);
    }

    private static String requiredString(JsonNode node) {
        if (!node.isString() || node.stringValue().isEmpty()) {
            throw WebProblem.INVALID_REQUEST.failure();
        }
        return node.stringValue();
    }

    private record CsrfResponse(String token) {
    }
}
