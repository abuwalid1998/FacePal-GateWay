-- The card rail (stage T, ADR-0025): a payment whose source is a linked card (a ctr_ reference)
-- runs through the token service and the merchant's acquirer instead of the payer's bank. The
-- rail is fixed at hand-over, because the source reference is cleared once the payment is sent.
ALTER TABLE payments ADD COLUMN IF NOT EXISTS rail VARCHAR(8) NOT NULL DEFAULT 'bank';
