-- The standard role each acting role derives from (ADR-0026): the signed headers carry it as
-- `base`, so the gateway can check a bank's cloned role (for example OPS-NIGHT) as OPS.
ALTER TABLE actions ADD COLUMN IF NOT EXISTS maker_base VARCHAR(8);
ALTER TABLE actions ADD COLUMN IF NOT EXISTS checker_base VARCHAR(8);
