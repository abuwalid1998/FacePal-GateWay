-- CU-05 (ADR-0043): the dashboard finds a customer's payments by their devices.
CREATE INDEX IF NOT EXISTS payments_tenant_device ON payments (tenant_id, device_id, created_at DESC, id DESC) WHERE device_id IS NOT NULL;
