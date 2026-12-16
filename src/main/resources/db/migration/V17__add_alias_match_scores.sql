ALTER TABLE person_match_score
    ADD COLUMN alias_name_score DOUBLE PRECISION,
    ADD COLUMN overall_match_score_with_alias DOUBLE PRECISION;
