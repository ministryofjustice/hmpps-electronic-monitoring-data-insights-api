CREATE TABLE person_search_lease (
    crn VARCHAR(7) PRIMARY KEY,
    owner UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
