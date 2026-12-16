-- Photo uploads (F-13, BE1-14, tech-design §A5.4).
--
-- A row per upload. The browser PUTs the original straight to the private
-- uploads bucket under incoming/{owner_id}/{id}; the worker turns it into JPEG
-- derivatives under m/{id}/ in the public bucket and deletes the original.
--
-- status: PENDING (URL handed out) -> QUEUED (object confirmed) -> PROCESSING
-- (claimed by a worker) -> READY or REJECTED (reason). DELETED once the
-- cleanup removed its objects (an orphan, or an image taken off its listing).
-- attached_property_id: the listing that shows it; detached_at: when a listing
-- stopped showing it (its derivatives are deleted 7 days later, after CDN TTLs).
CREATE TABLE media_uploads (
    id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id             uuid         NOT NULL,
    status               varchar(16)  NOT NULL DEFAULT 'PENDING',
    reason               varchar(32),
    content_type         varchar(32)  NOT NULL,
    size_bytes           bigint       NOT NULL,
    width                integer,
    height               integer,
    dhash                bigint,
    attempts             integer      NOT NULL DEFAULT 0,
    attached_property_id uuid         REFERENCES properties (id) ON DELETE SET NULL,
    created_at           timestamptz  NOT NULL DEFAULT now(),
    completed_at         timestamptz,
    claimed_at           timestamptz,
    processed_at         timestamptz,
    detached_at          timestamptz,
    deleted_at           timestamptz,

    CONSTRAINT ck_media_uploads_status CHECK (status IN ('PENDING', 'QUEUED', 'PROCESSING', 'READY', 'REJECTED',
                                                         'DELETED')),
    CONSTRAINT ck_media_uploads_size CHECK (size_bytes > 0)
);

CREATE INDEX ix_media_uploads_owner ON media_uploads (owner_id, created_at);
CREATE INDEX ix_media_uploads_queue ON media_uploads (status, completed_at) WHERE status IN ('QUEUED', 'PROCESSING');
CREATE INDEX ix_media_uploads_unattached ON media_uploads (created_at)
    WHERE attached_property_id IS NULL AND status <> 'DELETED';

ALTER TABLE property_images ADD COLUMN media_id uuid REFERENCES media_uploads (id) ON DELETE SET NULL;
CREATE INDEX ix_property_images_media ON property_images (media_id) WHERE media_id IS NOT NULL;
