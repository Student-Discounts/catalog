CREATE TABLE catalog_lifecycle_actions (
    id uuid PRIMARY KEY,
    action varchar(16) NOT NULL CHECK (action IN ('SUSPEND', 'RESTORE', 'ARCHIVE', 'REINSTATE', 'REPLACE')),
    offer_id uuid NOT NULL REFERENCES offers(id),
    from_status offer_status NOT NULL,
    to_status offer_status NOT NULL,
    approved_version_id uuid NOT NULL,
    actor_id uuid,
    reason varchar(2000) NOT NULL CHECK (btrim(reason) <> ''),
    correlation_id varchar(64),
    occurred_at timestamptz NOT NULL,
    CONSTRAINT catalog_lifecycle_actor_matches_action CHECK ((action IN ('REINSTATE', 'REPLACE')) = (actor_id IS NULL)),
    CONSTRAINT catalog_lifecycle_status_changes CHECK (from_status <> to_status)
);

CREATE INDEX catalog_lifecycle_offer_idx ON catalog_lifecycle_actions(offer_id, occurred_at, id);
CREATE INDEX catalog_lifecycle_version_idx ON catalog_lifecycle_actions(approved_version_id, occurred_at, id);

CREATE FUNCTION catalog_lifecycle_actions_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'lifecycle actions are append-only' USING ERRCODE = 'check_violation';
END;
$$;

CREATE TRIGGER catalog_lifecycle_actions_immutable BEFORE UPDATE OR DELETE ON catalog_lifecycle_actions
    FOR EACH ROW EXECUTE FUNCTION catalog_lifecycle_actions_append_only();

CREATE TABLE catalog_submission_notices (
    submission_id uuid PRIMARY KEY,
    event_type varchar(40) NOT NULL CHECK (event_type IN ('SubmissionSuspended', 'SubmissionArchived')),
    row_version int NOT NULL CHECK (row_version >= 0),
    sent_at timestamptz NOT NULL
);

CREATE INDEX offers_approved_version_status_idx ON offers(approved_version_id, status);

ALTER TABLE catalog_publications ADD COLUMN place_row_version int CHECK (place_row_version >= 0);
