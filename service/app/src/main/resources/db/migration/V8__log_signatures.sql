CREATE TABLE log_stream_host (
    host text PRIMARY KEY
);

CREATE TABLE log_signature (
    host text NOT NULL REFERENCES log_stream_host,
    fingerprint bytea NOT NULL,
    first_seen timestamptz NOT NULL,
    PRIMARY KEY (host, fingerprint)
);

CREATE INDEX log_signature_host_time_idx ON log_signature (host, first_seen);
