-- Existing messages start at revision zero without changing their notes or timestamps.
ALTER TABLE contact_messages
    ADD COLUMN revision bigint NOT NULL DEFAULT 0
    CONSTRAINT contact_messages_revision_nonnegative CHECK (revision >= 0);
