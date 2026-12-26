-- Keeps the W3C traceparent of the request that wrote an outbox row, so the
-- poller can publish it inside the same trace however late or on whichever
-- attempt the publish succeeds. Applied by a service migration extending
-- com.ems.common.outbox.OutboxTraceContextMigration; see docs/observability.md.
--
-- Like outbox.sql, never edit this after it has shipped: add another script.

-- "00-<32 hex>-<16 hex>-<2 hex>": 55 characters. Null when no span was active.
ALTER TABLE outbox_event ADD COLUMN IF NOT EXISTS trace_parent varchar(55);
