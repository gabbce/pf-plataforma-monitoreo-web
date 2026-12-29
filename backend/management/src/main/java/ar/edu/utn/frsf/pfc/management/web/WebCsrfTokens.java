package ar.edu.utn.frsf.pfc.management.web;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.stereotype.Service;

@Service
class WebCsrfTokens implements CsrfTokenRepository {

    static final String CSRF_HEADER = "X-CSRF-TOKEN";

    private final JdbcClient jdbc;
    private final Clock clock;
    private final WebAuthConfiguration.Settings settings;

    WebCsrfTokens(JdbcClient jdbc, Clock clock, WebAuthConfiguration.Settings settings) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.settings = settings;
    }

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
        return token(WebCookies.newToken());
    }

    @Override
    public CsrfToken loadToken(HttpServletRequest request) {
        if (request.getAttribute(WebSessions.CURRENT_SESSION) instanceof WebSessions.Session session) {
            var value = session.logoutCsrfToken();
            if (value == null && "GET".equals(request.getMethod())) {
                value = issueLogoutToken(session);
            }
            return value == null ? null : token(value);
        }
        return WebCookies.digestFrom(request, WebCookies.CONTEXT)
                .flatMap(digest -> jdbc.sql("""
                        SELECT csrf_token FROM web_login_context
                        WHERE context_digest = :digest AND expires_at > :now
                        """)
                        .param("digest", digest)
                        .param("now", now())
                        .query(String.class).optional())
                .map(WebCsrfTokens::token)
                .orElse(null);
    }

    @Override
    public void saveToken(CsrfToken csrf, HttpServletRequest request, HttpServletResponse response) {
        if (request.getAttribute(WebSessions.CURRENT_SESSION) != null) {
            return;
        }
        if (csrf == null) {
            WebCookies.digestFrom(request, WebCookies.CONTEXT).ifPresent(digest ->
                    jdbc.sql("DELETE FROM web_login_context WHERE context_digest = :digest")
                            .param("digest", digest).update());
            WebCookies.clear(response, WebCookies.CONTEXT);
            return;
        }
        // An invalid login POST cannot establish an anonymous context.
        if (!"GET".equals(request.getMethod())) {
            return;
        }
        var issued = now();
        jdbc.sql("DELETE FROM web_login_context WHERE expires_at <= :now").param("now", issued).update();
        var context = WebCookies.newToken();
        jdbc.sql("""
                INSERT INTO web_login_context (context_digest, csrf_token, expires_at)
                VALUES (:digest, :token, :expires)
                """)
                .param("digest", WebCookies.digest(context))
                .param("token", csrf.getToken())
                .param("expires", issued.plus(settings.csrfTtl()))
                .update();
        WebCookies.set(response, WebCookies.CONTEXT, context);
    }

    void consumeContext(HttpServletRequest request) {
        var contextDigest = WebCookies.digestFrom(request, WebCookies.CONTEXT)
                .orElseThrow(WebProblem.INVALID_CSRF::failure);
        var createdAt = now();
        var consumed = jdbc.sql("""
                DELETE FROM web_login_context
                WHERE context_digest = :digest AND csrf_token = :token AND expires_at > :now
                """)
                .param("digest", contextDigest)
                .param("token", request.getHeader(CSRF_HEADER))
                .param("now", createdAt)
                .update();
        if (consumed != 1) {
            throw WebProblem.INVALID_CSRF.failure();
        }
    }

    private String issueLogoutToken(WebSessions.Session session) {
        return jdbc.sql("""
                UPDATE web_session s SET logout_csrf_token = COALESCE(s.logout_csrf_token, :token)
                FROM web_user u
                WHERE s.session_digest = :digest AND COALESCE(s.remember_until, s.expires_at) > :now
                      AND s.user_id = u.user_id AND NOT s.revoked
                RETURNING s.logout_csrf_token
                """)
                .param("digest", session.digest())
                .param("token", WebCookies.newToken())
                .param("now", now())
                .query(String.class).optional()
                .orElseThrow(WebProblem.SESSION_REQUIRED::failure);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    private static CsrfToken token(String value) {
        return new DefaultCsrfToken(CSRF_HEADER, "_csrf", value);
    }
}
