-- Replacing a listing's photos re-inserts them at positions 0..n while the
-- old rows still hold those positions. Hibernate flushes inserts before the
-- orphan-removal deletes, so a non-deferrable unique check fires mid-flush and
-- every photo edit failed with 409 (API-1). Checked at commit instead, the
-- invariant still holds for the committed state, which is the one that matters.
ALTER TABLE property_images DROP CONSTRAINT uq_property_images_position;
ALTER TABLE property_images
    ADD CONSTRAINT uq_property_images_position UNIQUE (property_id, position)
    DEFERRABLE INITIALLY DEFERRED;
