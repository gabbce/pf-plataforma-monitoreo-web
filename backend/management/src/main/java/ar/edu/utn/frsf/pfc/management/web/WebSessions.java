package ar.edu.utn.frsf.pfc.management.web;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class WebSessions {

    static final String CURRENT_SESSION = "pfc.web.currentSession";

    private static final String LOOKUP = """
            SELECT s.*, u.account_identity, u.active AND EXISTS (
                SELECT 1 FROM web_user_role r WHERE r.user_id = u.user_id AND r.role_id IN (:technician, :owner)
            ) AS allowed
            FROM web_session s JOIN web_user u USING (user_id)
            WHERE
            """;

    private final JdbcClient jdbc;
    private final WebCredentials credentials;
    private final WebCsrfTokens csrf;
    private final Clock clock;
    private final WebAuthConfiguration.Settings settings;

    WebSessions(JdbcClient jdbc, WebCredentials credentials, WebCsrfTokens csrf, Clock clock,
            WebAuthConfiguration.Settings settings) {
        this.jdbc = jdbc;
        this.credentials = credentials;
        this.csrf = csrf;
        this.clock = clock;
        this.settings = settings;
    }

    @Transactional
    public Issued login(String identifier, String password, boolean rememberMe, HttpServletRequest request) {
        var authentication = UsernamePasswordAuthenticationToken.unauthenticated(identifier, password);
        WebCredentials.Principal principal;
        try {
            principal = (WebCredentials.Principal) credentials.authenticate(authentication).getPrincipal();
        } catch (BadCredentialsException exception) {
            throw WebProblem.INVALID_CREDENTIALS.failure();
        } finally {
            authentication.eraseCredentials();
        }
        csrf.consumeContext(request);
        jdbc.sql("DELETE FROM web_session WHERE COALESCE(remember_until, expires_at) <= :now")
                .param("now", now()).update();
        jdbc.sql("""
                UPDATE web_session SET revoked = true
                WHERE session_digest = :session OR remember_digest = :remember
                      OR previous_remember_digest = :remember
                """)
                .param("session", WebCookies.digestFrom(request, WebCookies.SESSION).orElse(null))
                .param("remember", WebCookies.digestFrom(request, WebCookies.REMEMBER).orElse(null))
                .update();

        var start = now();
        var status = initialStatus(UUID.randomUUID(), principal.accountIdentity(), start,
                rememberMe ? start.plus(settings.rememberTtl()) : null);
        var session = WebCookies.newToken();
        var remember = rememberMe ? WebCookies.newToken() : null;
        jdbc.sql("""
                INSERT INTO web_session (login_id, user_id, session_digest, expires_at, absolute_expires_at,
                                         remember_digest, remember_until)
                VALUES (:id, :user, :session, :expires, :absolute, :remember, :until)
                """)
                .param("id", status.identity())
                .param("user", principal.id())
                .param("session", WebCookies.digest(session))
                .param("expires", status.expiresAt())
                .param("absolute", status.absoluteExpiresAt())
                .param("remember", remember == null ? null : WebCookies.digest(remember))
                .param("until", status.rememberUntil())
                .update();
        return new Issued(status, session, remember);
    }

    @Transactional
    public Issued restore(HttpServletRequest request) {
        csrf.consumeContext(request);
        var current = WebCookies.digestFrom(request, WebCookies.SESSION);
        if (current.isPresent()) {
            var session = lookup(Credential.SESSION, current.get()).orElseThrow(WebProblem.SESSION_REQUIRED::failure);
            session.requireAccess();
            if (session.active()) {
                return new Issued(session.status(), null, null);
            }
        }
        var digest = WebCookies.digestFrom(request, WebCookies.REMEMBER)
                .orElseThrow(WebProblem.SESSION_REQUIRED::failure);
        var previous = lookup(Credential.RESTORE, digest).orElseThrow(WebProblem.SESSION_REQUIRED::failure);
        previous.requireAccess();
        if (current.isPresent() && !current.get().equals(previous.digest())) {
            throw WebProblem.ACCESS_DENIED.failure();
        }
        var until = previous.status().rememberUntil();
        var start = now();
        if (!until.isAfter(start)) {
            throw WebProblem.SESSION_REQUIRED.failure();
        }
        var status = initialStatus(previous.status().identity(), previous.status().accountIdentity(), start, until);
        var session = WebCookies.newToken();
        var remember = WebCookies.newToken();
        jdbc.sql("""
                UPDATE web_session SET session_digest = :session, expires_at = :expires, absolute_expires_at = :absolute,
                    previous_remember_digest = remember_digest, previous_logout_csrf_token = logout_csrf_token,
                    remember_digest = :remember, logout_csrf_token = NULL
                WHERE login_id = :id
                """)
                .param("session", WebCookies.digest(session))
                .param("expires", status.expiresAt())
                .param("absolute", status.absoluteExpiresAt())
                .param("remember", WebCookies.digest(remember))
                .param("id", status.identity())
                .update();
        return new Issued(status, session, remember);
    }

    @Transactional
    public Status activity(Session session) {
        var current = lookup(Credential.ACTIVITY, session.digest()).orElseThrow(WebProblem.SESSION_REQUIRED::failure);
        current.requireActive();
        var status = current.status();
        var expiry = earliest(status.serverTime().plus(settings.sessionTtl()), status.absoluteExpiresAt(),
                status.rememberUntil());
        jdbc.sql("UPDATE web_session SET expires_at = :expiry WHERE session_digest = :digest")
                .param("expiry", expiry)
                .param("digest", session.digest())
                .update();
        return new Status(status.identity(), status.accountIdentity(), status.serverTime(), expiry,
                status.absoluteExpiresAt(), status.rememberUntil());
    }

    private Status initialStatus(UUID identity, UUID accountIdentity, OffsetDateTime start, OffsetDateTime until) {
        var absolute = start.plus(settings.absoluteTtl());
        var expiry = earliest(start.plus(settings.sessionTtl()), absolute, until);
        return new Status(identity, accountIdentity, start, expiry, absolute, until);
    }

    private static OffsetDateTime earliest(OffsetDateTime idle, OffsetDateTime absolute, OffsetDateTime until) {
        var expiry = idle.isBefore(absolute) ? idle : absolute;
        return until != null && until.isBefore(expiry) ? until : expiry;
    }

    Session authenticatedSession(HttpServletRequest request) {
        return WebCookies.digestFrom(request, WebCookies.SESSION).flatMap(this::activeSession)
                .orElseThrow(WebProblem.SESSION_REQUIRED::failure);
    }

    Optional<Session> authenticatedToken(String token) {
        return WebCookies.validatedDigest(token).flatMap(this::activeSession);
    }

    private Optional<Session> activeSession(String digest) {
        return lookup(Credential.SESSION, digest).map(Session::requireActive);
    }

    Session forLogout(HttpServletRequest request) {
        var session = WebCookies.digestFrom(request, WebCookies.SESSION)
                .flatMap(digest -> lookup(Credential.SESSION, digest));
        if (session.isPresent() && session.get().active() && !session.get().revoked()) {
            return session.get();
        }
        var digest = WebCookies.digestFrom(request, WebCookies.REMEMBER)
                .orElseThrow(WebProblem.SESSION_REQUIRED::failure);
        var credential = "DELETE".equals(request.getMethod()) ? Credential.LOGOUT : Credential.REMEMBER;
        return lookup(credential, digest)
                .filter(value -> !value.revoked() && value.status().rememberUntil().isAfter(value.status().serverTime()))
                .orElseThrow(WebProblem.SESSION_REQUIRED::failure);
    }

    void logout(Session session) {
        // A logout whose CSRF was verified before a rotation still revokes that entire login.
        var revoked = jdbc.sql("""
                UPDATE web_session SET revoked = true
                WHERE login_id = :id AND NOT revoked AND COALESCE(remember_until, expires_at) > :now
                """)
                .param("id", session.status().identity())
                .param("now", now())
                .update();
        if (revoked != 1) {
            throw WebProblem.SESSION_REQUIRED.failure();
        }
    }

    private Optional<Session> lookup(Credential credential, String digest) {
        return jdbc.sql(LOOKUP + credential.predicate)
                .param("technician", WebCredentials.TECHNICAL_SERVICE)
                .param("owner", WebCredentials.OWNER)
                .param("digest", digest)
                .query((row, index) -> {
                    var status = new Status(row.getObject("login_id", UUID.class),
                            row.getObject("account_identity", UUID.class), now(),
                            row.getObject("expires_at", OffsetDateTime.class),
                            row.getObject("absolute_expires_at", OffsetDateTime.class),
                            row.getObject("remember_until", OffsetDateTime.class));
                    var previous = credential == Credential.LOGOUT
                            && digest.equals(row.getString("previous_remember_digest"));
                    return new Session(row.getString("session_digest"), row.getLong("user_id"),
                            row.getString(previous ? "previous_logout_csrf_token" : "logout_csrf_token"),
                            row.getBoolean("revoked"), row.getBoolean("allowed"), status);
                }).optional();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    private enum Credential {
        SESSION("s.session_digest = :digest"),
        ACTIVITY("s.session_digest = :digest FOR UPDATE OF s"),
        REMEMBER("s.remember_digest = :digest"),
        RESTORE("s.remember_digest = :digest FOR UPDATE OF s"),
        // Only DELETE may finish an in-flight logout using the previous CSRF and remember cookie.
        LOGOUT("s.remember_digest = :digest OR s.previous_remember_digest = :digest");

        private final String predicate;

        Credential(String predicate) {
            this.predicate = predicate;
        }
    }

    record Status(UUID identity, UUID accountIdentity, OffsetDateTime serverTime, OffsetDateTime expiresAt,
            OffsetDateTime absoluteExpiresAt, OffsetDateTime rememberUntil) {
    }

    record Session(String digest, long userId, String logoutCsrfToken, boolean revoked, boolean allowed, Status status) {

        boolean active() {
            return status.expiresAt().isAfter(status.serverTime());
        }

        void requireAccess() {
            if (revoked || !allowed) {
                throw WebProblem.ACCESS_DENIED.failure();
            }
        }

        Session requireActive() {
            requireAccess();
            if (!active()) {
                throw WebProblem.SESSION_REQUIRED.failure();
            }
            return this;
        }

        @Override
        public String toString() {
            return "Session[redacted]";
        }
    }

    record Issued(Status status, String session, String remember) {

        void writeCookies(HttpServletResponse response) {
            WebCookies.clear(response, WebCookies.CONTEXT);
            if (session == null) {
                return;
            }
            WebCookies.set(response, WebCookies.SESSION, session);
            if (remember == null) {
                WebCookies.clear(response, WebCookies.REMEMBER);
            } else {
                WebCookies.remember(response, remember, Duration.between(status.serverTime(), status.rememberUntil()));
            }
        }

        @Override
        public String toString() {
            return "Issued[redacted]";
        }
    }
}
