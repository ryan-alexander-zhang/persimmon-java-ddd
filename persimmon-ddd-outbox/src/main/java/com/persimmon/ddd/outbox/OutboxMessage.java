package com.persimmon.ddd.outbox;

import java.time.Instant;

/**
 * One outbox row as the relay sees it: envelope metadata, JSON payload, tenant and trace context.
 * {@code createdAt} is when it joined its subject's queue: when it was written or, for a scheduled
 * command, when it fell due.
 */
public record OutboxMessage(
    String eventId,
    String source,
    String type,
    int version,
    String payload,
    Instant occurredAt,
    String subject,
    String correlationId,
    String causationId,
    String destination,
    String tenantId,
    String traceparent,
    String tracestate,
    int attempts,
    Instant createdAt) {

  /** One that is not a row, or not yet: it counts as created when it occurred. */
  public OutboxMessage(
      String eventId, String source, String type, int version, String payload, Instant occurredAt, String subject,
      String correlationId, String causationId, String destination, String tenantId, String traceparent,
      String tracestate, int attempts) {
    this(eventId, source, type, version, payload, occurredAt, subject, correlationId, causationId, destination,
        tenantId, traceparent, tracestate, attempts, occurredAt);
  }
}
