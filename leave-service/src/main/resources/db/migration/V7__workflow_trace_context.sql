-- Item 48: the context of the request that started an approval or cancellation workflow, so the
-- recovery poller can advance later steps in the same trace and under the same correlation id
-- (docs/observability.md). Both nullable: rows written before this keep running, untraced.
ALTER TABLE leave_workflow ADD COLUMN IF NOT EXISTS trace_parent varchar(55);
ALTER TABLE leave_workflow ADD COLUMN IF NOT EXISTS correlation_id varchar(64);
