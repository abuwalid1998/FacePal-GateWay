-- RP-28 limits and caps compliance (ADR-0050): from now on an assessment keeps the limits it
-- applied in the payment's currency (the lower of the customer's and the bank's) and the day's
-- total with this payment, so a breach can be shown later. Older rows have none and are counted
-- as "limits not recorded", never as breaches.
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS limit_per_payment NUMERIC(17, 2);
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS limit_daily NUMERIC(17, 2);
ALTER TABLE risk_assessments ADD COLUMN IF NOT EXISTS daily_total NUMERIC(17, 2);
