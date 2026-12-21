-- P1 only needs positive integer intervals in seconds.
CREATE TABLE parameter_definition (
    type_id TEXT NOT NULL REFERENCES machine_type,
    parameter_key TEXT NOT NULL CHECK (btrim(parameter_key) <> ''),
    value_type TEXT NOT NULL CHECK (value_type = 'INTEGER'),
    unit TEXT NOT NULL CHECK (unit = 's'),
    PRIMARY KEY (type_id, parameter_key)
);

CREATE TABLE parameter_assignment (
    type_id TEXT NOT NULL,
    parameter_key TEXT NOT NULL,
    instance_id TEXT,
    interval_seconds INTEGER NOT NULL CHECK (interval_seconds > 0),
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    FOREIGN KEY (type_id, parameter_key) REFERENCES parameter_definition,
    FOREIGN KEY (instance_id, type_id) REFERENCES machine_instance (instance_id, type_id),
    UNIQUE NULLS NOT DISTINCT (type_id, parameter_key, instance_id, valid_from),
    CHECK (isfinite(valid_from) AND (valid_until IS NULL OR (isfinite(valid_until) AND valid_until > valid_from))),
    EXCLUDE USING GIST (
        type_id public.gist_text_ops WITH =,
        parameter_key public.gist_text_ops WITH =,
        tstzrange(valid_from, valid_until, '[)') WITH &&
    ) WHERE (instance_id IS NULL),
    EXCLUDE USING GIST (
        instance_id public.gist_text_ops WITH =,
        parameter_key public.gist_text_ops WITH =,
        tstzrange(valid_from, valid_until, '[)') WITH &&
    ) WHERE (instance_id IS NOT NULL)
);

CREATE TABLE configuration_version (
    instance_id TEXT NOT NULL REFERENCES machine_instance,
    config_version TEXT NOT NULL DEFAULT gen_random_uuid()::text,
    generated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    parameters JSONB NOT NULL CHECK (jsonb_typeof(parameters) = 'object' AND parameters <> '{}'),
    PRIMARY KEY (instance_id, config_version),
    CHECK (valid_until IS NULL OR valid_until > valid_from)
);

CREATE TABLE configuration_result (
    instance_id TEXT NOT NULL,
    result_id TEXT NOT NULL,
    producer_id TEXT NOT NULL,
    config_version TEXT NOT NULL,
    result TEXT NOT NULL,
    applied_config_version TEXT,
    reason TEXT,
    reported_at TIMESTAMPTZ,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (instance_id, result_id),
    FOREIGN KEY (instance_id, config_version) REFERENCES configuration_version,
    FOREIGN KEY (instance_id, applied_config_version) REFERENCES configuration_version,
    CHECK ((result = 'APPLIED' AND applied_config_version IS NOT NULL
                AND applied_config_version = config_version AND reason IS NULL)
        OR (result = 'REJECTED' AND reason IS NOT NULL AND btrim(reason) <> ''
                AND applied_config_version IS DISTINCT FROM config_version))
);
