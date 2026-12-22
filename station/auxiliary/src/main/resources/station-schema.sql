CREATE TABLE station_identity (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    instance_id TEXT NOT NULL,
    producer_id TEXT NOT NULL,
    last_sequence INTEGER NOT NULL DEFAULT 0 CHECK (last_sequence >= 0)
) STRICT;

CREATE TABLE configuration_version (
    version TEXT PRIMARY KEY,
    document TEXT NOT NULL CHECK (json_valid(document))
) STRICT;

CREATE TABLE configuration_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    applied_version TEXT REFERENCES configuration_version
) STRICT;

INSERT INTO configuration_state (id) VALUES (1);

CREATE TABLE configuration_result (
    decision INTEGER PRIMARY KEY,
    result_id TEXT NOT NULL UNIQUE,
    version TEXT NOT NULL REFERENCES configuration_version,
    result TEXT NOT NULL,
    applied_version TEXT REFERENCES configuration_version,
    reason TEXT,
    reported_at TEXT,
    confirmed INTEGER NOT NULL DEFAULT 0 CHECK (confirmed IN (0, 1)),
    CHECK ((result = 'APPLIED' AND applied_version IS version AND reason IS NULL)
        OR (result = 'REJECTED' AND applied_version IS NOT version AND length(trim(reason)) > 0 AND reason IS NOT NULL))
) STRICT;

CREATE TABLE scenario_run (
    run_id TEXT PRIMARY KEY,
    base_time TEXT NOT NULL,
    scenario TEXT NOT NULL CHECK (json_valid(scenario)),
    next_position INTEGER NOT NULL DEFAULT 0 CHECK (next_position >= 0)
) STRICT;

CREATE TABLE operational_record (
    sequence INTEGER PRIMARY KEY CHECK (sequence > 0),
    record_id TEXT NOT NULL UNIQUE,
    run_id TEXT NOT NULL REFERENCES scenario_run,
    position INTEGER NOT NULL CHECK (position >= 0),
    occurred_at TEXT NOT NULL,
    applied_version TEXT NOT NULL REFERENCES configuration_version,
    definition_id TEXT NOT NULL,
    subsystem_id TEXT,
    value TEXT,
    unit TEXT NOT NULL,
    quality TEXT NOT NULL CHECK (quality IN ('VALID', 'MISSING', 'INVALID', 'NOT_EVALUABLE')),
    delivery TEXT NOT NULL DEFAULT 'PENDING' CHECK (delivery IN ('PENDING', 'CONFIRMED', 'REJECTED')),
    UNIQUE (run_id, position)
) STRICT;

CREATE INDEX pending_record ON operational_record (sequence) WHERE delivery = 'PENDING';

CREATE TABLE delivery_result (
    attempt INTEGER PRIMARY KEY,
    record_id TEXT NOT NULL REFERENCES operational_record(record_id),
    status TEXT NOT NULL CHECK (status IN ('ACCEPTED', 'ALREADY_STORED', 'RETRY', 'REJECTED')),
    storage_class TEXT CHECK (storage_class IN ('OPERATIONAL', 'REVIEW')),
    reason TEXT,
    CHECK ((status IN ('ACCEPTED', 'ALREADY_STORED')) = (storage_class IS NOT NULL))
) STRICT;

CREATE INDEX record_attempt ON delivery_result (record_id, attempt);

PRAGMA user_version = 1;
