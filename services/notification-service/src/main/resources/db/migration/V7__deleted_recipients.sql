-- The owner deleted the account, which is final; enabled = false alone may be an
-- admin deactivation, which deletes nothing. A deleted recipient's messages and
-- preferences are deleted, and nothing new is stored for them.
ALTER TABLE recipient_contacts ADD COLUMN deleted boolean NOT NULL DEFAULT false;
