CREATE TABLE work_session (
    session_sequence INTEGER PRIMARY KEY CHECK (session_sequence > 0),
    work_session_id TEXT NOT NULL UNIQUE,
    power_marker TEXT NOT NULL UNIQUE,
    started_at TEXT NOT NULL,
    ended_at TEXT,
    state TEXT NOT NULL CHECK (state IN ('ON', 'OFF', 'CUT')),
    activity_sequence INTEGER NOT NULL DEFAULT 0 CHECK (activity_sequence >= 0),
    CHECK ((state = 'OFF') = (ended_at IS NOT NULL)),
    UNIQUE (work_session_id, session_sequence)
) STRICT;

CREATE UNIQUE INDEX one_powered_session ON work_session(state) WHERE state = 'ON';

ALTER TABLE station_identity ADD COLUMN power_marker TEXT REFERENCES work_session(power_marker);
ALTER TABLE simulation ADD COLUMN work_session_id TEXT REFERENCES work_session(work_session_id);

ALTER TABLE operational_record RENAME TO previous_record;
ALTER TABLE delivery_result RENAME TO previous_delivery;

CREATE TABLE operational_record (
    sequence INTEGER PRIMARY KEY CHECK (sequence > 0),
    record_id TEXT NOT NULL UNIQUE,
    run_id TEXT REFERENCES scenario_run,
    position INTEGER CHECK (position >= 0),
    occurred_at TEXT NOT NULL,
    applied_version TEXT REFERENCES configuration_version,
    definition_id TEXT NOT NULL,
    subsystem_id TEXT,
    value TEXT,
    unit TEXT,
    quality TEXT CHECK (quality IN ('VALID', 'MISSING', 'INVALID', 'NOT_EVALUABLE')),
    delivery TEXT NOT NULL DEFAULT 'PENDING' CHECK (delivery IN ('PENDING', 'CONFIRMED', 'REJECTED')),
    work_session_id TEXT,
    session_sequence INTEGER,
    FOREIGN KEY (work_session_id, session_sequence) REFERENCES work_session(work_session_id, session_sequence),
    CHECK ((work_session_id IS NULL) = (session_sequence IS NULL)),
    CHECK ((run_id IS NOT NULL AND position IS NOT NULL AND applied_version IS NOT NULL
            AND unit IS NOT NULL AND quality IS NOT NULL)
        OR (run_id IS NULL AND work_session_id IS NOT NULL AND position IS NULL AND applied_version IS NULL
            AND definition_id IN ('station.session.started', 'station.session.ended')
            AND subsystem_id IS NULL AND value IS NULL AND unit IS NULL AND quality IS NULL)),
    UNIQUE (run_id, position)
) STRICT;

INSERT INTO operational_record SELECT *, NULL, NULL FROM previous_record;

CREATE TABLE delivery_result (
    attempt INTEGER PRIMARY KEY,
    record_id TEXT NOT NULL REFERENCES operational_record(record_id),
    status TEXT NOT NULL CHECK (status IN ('ACCEPTED', 'ALREADY_STORED', 'RETRY', 'REJECTED')),
    storage_class TEXT CHECK (storage_class IN ('OPERATIONAL', 'REVIEW')),
    reason TEXT,
    CHECK ((status IN ('ACCEPTED', 'ALREADY_STORED')) = (storage_class IS NOT NULL))
) STRICT;

INSERT INTO delivery_result SELECT * FROM previous_delivery;
DROP TABLE previous_delivery;
DROP TABLE previous_record;

CREATE INDEX pending_record ON operational_record (sequence) WHERE delivery = 'PENDING';
CREATE INDEX record_attempt ON delivery_result (record_id, attempt);
CREATE UNIQUE INDEX session_event ON operational_record (work_session_id, definition_id) WHERE run_id IS NULL;
CREATE INDEX session_occurrence ON operational_record (work_session_id, rtrim(occurred_at, 'Z')) WHERE run_id IS NOT NULL;

PRAGMA user_version = 3;
