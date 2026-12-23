package com.persimmon.ddd.outbox;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Durable state of the outbox, the dead-letter table and the inbox. */
public interface OutboxStore {
  enum DeadLetterReason {
    PERMANENT,
    RETRIES_EXHAUSTED
  }

  /** Inside the caller's transaction. */
  default void insert(OutboxMessage message, Instant createdAt) {
    insert(message, createdAt, null);
  }

  /**
   * Inside the caller's transaction. {@code createdAt} is the row's place in its subject's queue and
   * in claim order; a {@code dueAt} keeps the row from being claimed before then.
   */
  void insert(OutboxMessage message, Instant createdAt, Instant dueAt);

  /**
   * Leases up to {@code batchSize} rows due by {@code dueBy} whose lease, if any, has run out by
   * {@code leaseNow}, oldest first, never a row whose subject still has an older unsent row, and
   * returns them. {@code dueBy} is the application's clock; {@code leaseNow} and {@code leaseUntil}
   * are the wall clock, so moving the application's clock never frees a live lease.
   */
  List<OutboxMessage> claim(
      Instant dueBy, Instant leaseNow, int maxAttempts, int batchSize, String token, Instant leaseUntil);

  /** Extends to {@code leaseUntil} the lease of every unsent row one of {@code tokens} still holds. */
  void renew(Collection<String> tokens, Instant leaseUntil);

  /** Marks the row sent and drops its lease, only while {@code token} holds it; false if it does not. */
  boolean markSent(String eventId, String token, Instant sentAt);

  /** Counts the attempt, schedules the next one and drops the lease, only while {@code token} holds it. */
  boolean scheduleRetry(String eventId, String token, Instant nextAttemptAt);

  /** Puts the row back until {@code until}, no attempt counted, and drops the lease, only while {@code token} holds it. */
  boolean putBack(String eventId, String token, Instant until);

  /** Moves the row to the dead-letter table, only while {@code token} holds it; false if it does not. */
  boolean deadLetter(
      OutboxMessage message, String token, int attempts, DeadLetterReason reason, String lastError, Instant failedAt);

  /** A dead letter without its payload, for operators. */
  record DeadLetter(
      String eventId, String source, String type, int version, String subject, String correlationId,
      String tenantId, int attempts, String reason, String lastError, Instant failedAt) {}

  /** Moves a dead letter back into the outbox with a clean attempt count; false if unknown. */
  boolean replay(String eventId, Instant now);

  /** Drops a dead letter for good; false if unknown. */
  boolean discard(String eventId);

  /** Newest first. */
  List<DeadLetter> deadLetters(int limit);

  long countPending();

  long countDeadLetters();

  Optional<Instant> oldestPendingCreatedAt();

  int deleteSentBefore(Instant sentBefore, int limit);

  /**
   * Deletes about {@code limit} of the oldest inbox records processed before the cutoff, never one of
   * a message still in the dead-letter table, so its replay still skips the contexts that succeeded.
   */
  int deleteInboxBefore(Instant processedBefore, int limit);

  /** Records the message for the consumer; true when it was already recorded. */
  boolean seenBefore(String consumer, String source, String messageKey, Instant now);

  /** Whether the consumer has recorded the message, without recording it. */
  boolean seen(String consumer, String source, String messageKey);
}
