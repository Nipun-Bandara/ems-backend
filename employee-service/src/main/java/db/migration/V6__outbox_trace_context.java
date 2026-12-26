package db.migration;

import com.ems.common.outbox.OutboxTraceContextMigration;

/** Adds outbox_event.trace_parent (item 48); the outbox table itself came from V1__init.sql. */
public class V6__outbox_trace_context extends OutboxTraceContextMigration {}
