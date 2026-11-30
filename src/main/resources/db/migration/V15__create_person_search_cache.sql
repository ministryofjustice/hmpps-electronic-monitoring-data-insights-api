CREATE TABLE person_search_cache (
    crn VARCHAR(7) PRIMARY KEY,
    person_id VARCHAR,
    cached_at TIMESTAMPTZ NOT NULL,
    candidates JSONB
);
