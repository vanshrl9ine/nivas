-- ---------------------------------------------------------------------------
-- notification-service schema.
--
-- Every message any service asks to send goes through one table, so "did the
-- seller get told about that lead" has exactly one place to look, and so a
-- redelivered command can be recognised and dropped by a unique key rather
-- than by hoping producers never retry.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- notification_deliveries -- the delivery log, and the retry queue
-- ---------------------------------------------------------------------------
CREATE TABLE notification_deliveries (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    -- Chosen by the producer (e.g. lead:<leadId>:owner). The unique constraint
    -- is the whole de-duplication mechanism: a second request with the same key
    -- inserts nothing, so it can never be sent twice, whichever path it took.
    dedupe_key      varchar(200) NOT NULL,
    template        varchar(64)  NOT NULL,
    channel         varchar(8)   NOT NULL,
    recipient_id    uuid,
    address         varchar(200),
    -- Needed to render on each attempt. Cleared once the delivery is final for
    -- templates that carry secrets (OTP codes), so the log is not a code store.
    params          jsonb,
    status          varchar(8)   NOT NULL DEFAULT 'QUEUED',
    attempts        integer      NOT NULL DEFAULT 0,
    last_error      text,
    -- When the next attempt may start. NULL once final (SENT, or FAILED with no
    -- attempts left or an error retrying cannot fix). Also used as a lease: an
    -- attempt moves it forward before sending, so a crash mid-send is retried
    -- later instead of being forgotten, and two workers cannot both claim it.
    next_attempt_at timestamptz,
    source_event_id uuid,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    sent_at         timestamptz,

    CONSTRAINT uq_notification_deliveries_dedupe UNIQUE (dedupe_key),
    CONSTRAINT ck_notification_deliveries_status CHECK (status IN ('QUEUED', 'SENT', 'FAILED')),
    CONSTRAINT ck_notification_deliveries_channel CHECK (channel IN ('SMS', 'EMAIL', 'PUSH', 'IN_APP')),
    CONSTRAINT ck_notification_deliveries_attempts CHECK (attempts >= 0)
);

-- The retry job's query is proportional to the backlog, not to history.
CREATE INDEX ix_notification_deliveries_due ON notification_deliveries (next_attempt_at)
    WHERE status IN ('QUEUED', 'FAILED') AND next_attempt_at IS NOT NULL;
CREATE INDEX ix_notification_deliveries_recipient ON notification_deliveries (recipient_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- in_app_notifications -- the per-user inbox
-- ---------------------------------------------------------------------------
-- (Not called inbox_events: that is nivas-messaging's consumed-event table.)
CREATE TABLE in_app_notifications (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_id uuid         NOT NULL,
    -- One inbox item per delivery, so a retried IN_APP delivery whose first
    -- attempt actually wrote the row cannot add a second one.
    delivery_id  uuid         NOT NULL REFERENCES notification_deliveries (id) ON DELETE CASCADE,
    template     varchar(64)  NOT NULL,
    title        varchar(200) NOT NULL,
    body         text         NOT NULL,
    link         varchar(500),
    created_at   timestamptz  NOT NULL DEFAULT now(),
    read_at      timestamptz,

    CONSTRAINT uq_in_app_notifications_delivery UNIQUE (delivery_id)
);

CREATE INDEX ix_in_app_notifications_recipient ON in_app_notifications (recipient_id, created_at DESC);
-- The badge count runs on every page load; keep it to the unread rows.
CREATE INDEX ix_in_app_notifications_unread ON in_app_notifications (recipient_id) WHERE read_at IS NULL;

-- ---------------------------------------------------------------------------
-- recipient_contacts -- replica of identity's users, from nivas.user.v1
-- ---------------------------------------------------------------------------
-- Lets "email the owner of this listing" resolve an address without calling
-- identity-service on every send (ADR 0008, rule 1).
CREATE TABLE recipient_contacts (
    user_id    uuid PRIMARY KEY,
    email      varchar(200),
    phone      varchar(32),
    full_name  varchar(120),
    enabled    boolean     NOT NULL DEFAULT true,
    version    bigint      NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);
