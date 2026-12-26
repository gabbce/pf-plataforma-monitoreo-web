CREATE TABLE simulation (
    run_id TEXT PRIMARY KEY REFERENCES scenario_run,
    mode TEXT NOT NULL CHECK (mode IN ('ACCELERATED','REALTIME','CONTINUOUS')),
    duration_seconds INTEGER CHECK (duration_seconds > 0),
    started_at TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('RUNNING','STOPPED','COMPLETED','FAILED')),
    next_second INTEGER NOT NULL DEFAULT 0 CHECK (next_second >= 0),
    rpm_reads INTEGER NOT NULL DEFAULT 0 CHECK (rpm_reads >= 0),
    coolant_reads INTEGER NOT NULL DEFAULT 0 CHECK (coolant_reads >= 0),
    version TEXT NOT NULL REFERENCES configuration_version,
    CHECK ((mode = 'CONTINUOUS') = (duration_seconds IS NULL)),
    CHECK (next_second <= duration_seconds OR duration_seconds IS NULL)
) STRICT;

CREATE UNIQUE INDEX one_active_simulation ON simulation(state) WHERE state = 'RUNNING';

PRAGMA user_version = 2;
