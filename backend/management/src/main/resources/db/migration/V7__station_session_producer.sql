CREATE TABLE station_session_producer (
    instance_id TEXT PRIMARY KEY,
    producer_id TEXT NOT NULL,
    FOREIGN KEY (instance_id, producer_id) REFERENCES station_credential (instance_id, producer_id)
);
