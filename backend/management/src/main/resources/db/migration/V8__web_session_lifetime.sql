ALTER TABLE web_user ADD COLUMN account_identity UUID NOT NULL DEFAULT gen_random_uuid() UNIQUE;

-- Preserve existing sessions without extending their original expiration.
ALTER TABLE web_session
    ADD COLUMN login_id UUID NOT NULL DEFAULT gen_random_uuid() UNIQUE,
    ADD COLUMN absolute_expires_at TIMESTAMPTZ,
    ADD COLUMN remember_digest TEXT UNIQUE CHECK (remember_digest ~ '^[0-9a-f]{64}$'),
    ADD COLUMN remember_until TIMESTAMPTZ CHECK (isfinite(remember_until)),
    ADD COLUMN previous_remember_digest TEXT UNIQUE CHECK (previous_remember_digest ~ '^[0-9a-f]{64}$'),
    ADD COLUMN previous_logout_csrf_token TEXT,
    ADD COLUMN revoked BOOLEAN NOT NULL DEFAULT false;

UPDATE web_session SET absolute_expires_at = expires_at;

ALTER TABLE web_session
    ALTER COLUMN absolute_expires_at SET NOT NULL,
    ADD CHECK (isfinite(absolute_expires_at) AND expires_at <= absolute_expires_at),
    ADD CHECK ((remember_digest IS NULL) = (remember_until IS NULL)),
    ADD CHECK (expires_at <= remember_until);

CREATE INDEX web_session_cleanup_idx ON web_session (COALESCE(remember_until, expires_at));
