-- ---------------------------------------------------------------------------
-- GST billing details and invoices (BE2-21, F-33).
--
-- billing_details: one row per user, what their invoices are made out to.
-- The GSTIN is checked (format, state code, check character) by the service;
-- the constraints here only keep the shape honest. With a GSTIN the state code
-- is the GSTIN's first two digits; without one it is the state the buyer
-- chose, so every invoice has a place of supply.
--
-- invoices gain the buyer's details and the seller's registration as they
-- were when the invoice was issued, plus the place of supply and the seller's
-- state as GST state codes. An issued invoice never changes: the trigger
-- refuses any UPDATE, so later edits to billing details (or to the seller's
-- configuration) can only ever affect the next invoice. Invoices issued before
-- this migration keep null in the new columns and their state names as they
-- were.
-- ---------------------------------------------------------------------------

CREATE TABLE billing_details (
    user_id        uuid PRIMARY KEY,
    legal_name     varchar(160) NOT NULL,
    gstin          varchar(15),
    address_line1  varchar(200) NOT NULL,
    address_line2  varchar(200),
    city           varchar(80)  NOT NULL,
    state_code     varchar(2)   NOT NULL,
    pincode        varchar(6)   NOT NULL,
    created_at     timestamptz  NOT NULL DEFAULT now(),
    updated_at     timestamptz  NOT NULL DEFAULT now(),

    CONSTRAINT ck_billing_details_gstin CHECK (gstin IS NULL OR gstin ~ '^[0-9]{2}[A-Z0-9]{13}$'),
    CONSTRAINT ck_billing_details_state CHECK (state_code ~ '^[0-9]{2}$'),
    CONSTRAINT ck_billing_details_gstin_state CHECK (gstin IS NULL OR substr(gstin, 1, 2) = state_code),
    CONSTRAINT ck_billing_details_pincode CHECK (pincode ~ '^[1-9][0-9]{5}$')
);

ALTER TABLE invoices ADD COLUMN buyer_legal_name     varchar(160);
ALTER TABLE invoices ADD COLUMN buyer_gstin          varchar(15);
ALTER TABLE invoices ADD COLUMN buyer_address        varchar(600);
ALTER TABLE invoices ADD COLUMN place_of_supply_code varchar(2);
ALTER TABLE invoices ADD COLUMN seller_state_code    varchar(2);
ALTER TABLE invoices ADD COLUMN seller_gstin         varchar(15);
ALTER TABLE invoices ADD COLUMN seller_legal_name    varchar(160);
ALTER TABLE invoices ADD COLUMN seller_address       varchar(600);

CREATE FUNCTION invoices_are_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'invoice % is issued and cannot be changed', OLD.invoice_number;
END;
$$;

CREATE TRIGGER tr_invoices_immutable BEFORE UPDATE ON invoices
    FOR EACH ROW EXECUTE FUNCTION invoices_are_immutable();
