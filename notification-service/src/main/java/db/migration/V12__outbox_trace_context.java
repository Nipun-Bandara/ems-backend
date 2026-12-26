package db.migration;

import com.ems.common.outbox.OutboxTraceContextMigration;

/** Adds outbox_event.trace_parent; see OutboxTraceContextMigration and docs/observability.md. */
public class V12__outbox_trace_context extends OutboxTraceContextMigration {}
