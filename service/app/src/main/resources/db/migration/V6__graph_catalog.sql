-- Одинаковый каталог при повторных опросах хранится один раз.
CREATE TABLE graph_catalog (
    fingerprint BYTEA PRIMARY KEY,
    hosts       JSONB NOT NULL
);
CREATE TABLE graph_catalog_observation (
    observed_at TIMESTAMPTZ PRIMARY KEY,
    fingerprint BYTEA NOT NULL REFERENCES graph_catalog
);
