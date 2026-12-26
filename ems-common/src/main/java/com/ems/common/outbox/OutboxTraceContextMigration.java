package com.ems.common.outbox;

/**
 * Adds {@code outbox_event.trace_parent} from the shared {@code db/common/outbox-trace-context.sql},
 * so a row remembers the trace of the request that wrote it (see {@code TraceContextCarrier}).
 * Applied the same way as {@link OutboxSchemaMigration}, in the next free slot of the service:
 *
 * <pre>{@code
 * package db.migration;
 *
 * public class V6__outbox_trace_context extends OutboxTraceContextMigration {}
 * }</pre>
 *
 * <p>The column is nullable and the script idempotent: rows written before it, or without an
 * active span, simply publish under a new trace.
 */
public abstract class OutboxTraceContextMigration extends OutboxSchemaMigration {

    @Override
    protected String script() {
        return "db/common/outbox-trace-context.sql";
    }
}
