package com.persimmon.ddd.outbox.mybatis;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.persimmon.ddd.outbox.OutboxMessage;
import com.persimmon.ddd.outbox.OutboxStore;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/** The three tables behind the outbox. Column names are the SQL ones; see {@code persimmon/db/migration/outbox}. */
public class MybatisOutboxStore implements OutboxStore {
  /**
   * {@code sent = FALSE}, in words no index answers to. With statistics from a quiet moment PostgreSQL
   * expects next to no pending row, and would read all of them for the few it is given the ids of.
   */
  private static final String NOT_SENT = "CASE WHEN sent THEN 1 ELSE 0 END = 0";

  private final OutboxMapper outbox;
  private final DeadLetterMapper deadLetters;
  private final InboxMapper inbox;

  public MybatisOutboxStore(OutboxMapper outbox, DeadLetterMapper deadLetters, InboxMapper inbox) {
    this.outbox = outbox;
    this.deadLetters = deadLetters;
    this.inbox = inbox;
  }

  @Override
  public void insert(OutboxMessage message, Instant createdAt, Instant dueAt) {
    OutboxRecord row = new OutboxRecord();
    copy(message, row);
    row.setSent(false);
    row.setAttempts(0);
    row.setCreatedAt(createdAt);
    row.setNextAttemptAt(dueAt);
    outbox.insert(row);
  }

  @Override
  public List<OutboxMessage> claim(
      Instant dueBy, Instant leaseNow, int maxAttempts, int batchSize, String token, Instant leaseUntil) {
    List<String> candidates = outbox.selectClaimable(maxAttempts, dueBy, leaseNow, batchSize);
    if (candidates.isEmpty()) {
      return List.of();
    }
    outbox.update(
        null,
        new UpdateWrapper<OutboxRecord>()
            .in("event_id", candidates)
            .apply(NOT_SENT)
            .and(w -> w.isNull("lease_until").or().le("lease_until", leaseNow))
            .set("lease_token", token)
            .set("lease_until", leaseUntil));
    return outbox
        .selectList(
            new QueryWrapper<OutboxRecord>()
                .eq("lease_token", token)
                .orderByAsc("created_at", "id"))
        .stream()
        .map(MybatisOutboxStore::toMessage)
        .toList();
  }

  @Override
  public void renew(Collection<String> tokens, Instant leaseUntil) {
    if (tokens.isEmpty()) {
      return;
    }
    outbox.update(
        null,
        new UpdateWrapper<OutboxRecord>().in("lease_token", tokens).set("lease_until", leaseUntil));
  }

  @Override
  public boolean markSent(String eventId, String token, Instant sentAt) {
    return outbox.update(null, unleased(held(eventId, token)).set("sent", true).set("sent_at", sentAt)) == 1;
  }

  @Override
  public boolean scheduleRetry(String eventId, String token, Instant nextAttemptAt) {
    return outbox.update(
            null,
            unleased(held(eventId, token)).setSql("attempts = attempts + 1").set("next_attempt_at", nextAttemptAt))
        == 1;
  }

  @Override
  public boolean putBack(String eventId, String token, Instant until) {
    return outbox.update(null, unleased(held(eventId, token)).set("next_attempt_at", until)) == 1;
  }

  /** The row leaves the outbox first, so a worker that lost it writes no dead letter. */
  @Override
  @Transactional
  public boolean deadLetter(
      OutboxMessage message, String token, int attempts, DeadLetterReason reason, String lastError, Instant failedAt) {
    if (outbox.delete(new QueryWrapper<OutboxRecord>().eq("event_id", message.eventId()).eq("lease_token", token)) != 1) {
      return false;
    }
    DeadLetterRecord row = new DeadLetterRecord();
    copy(message, row);
    row.setAttempts(attempts);
    row.setReason(reason.name());
    row.setLastError(lastError);
    row.setFailedAt(failedAt);
    deadLetters.insert(row);
    return true;
  }

  @Override
  @Transactional
  public boolean replay(String eventId, Instant now) {
    DeadLetterRecord dead =
        deadLetters.selectOne(new QueryWrapper<DeadLetterRecord>().eq("event_id", eventId));
    if (dead == null) {
      return false;
    }
    insert(
        new OutboxMessage(
            dead.getEventId(), dead.getSource(), dead.getType(), dead.getVersion(), dead.getPayload(),
            dead.getOccurredAt(), dead.getSubject(), dead.getCorrelationId(), dead.getCausationId(),
            dead.getDestination(), dead.getTenantId(), dead.getTraceparent(), dead.getTracestate(), 0),
        now);
    deadLetters.deleteById(dead.getId());
    return true;
  }

  @Override
  public boolean discard(String eventId) {
    return deadLetters.delete(new QueryWrapper<DeadLetterRecord>().eq("event_id", eventId)) > 0;
  }

  @Override
  public List<DeadLetter> deadLetters(int limit) {
    return deadLetters
        .selectList(new QueryWrapper<DeadLetterRecord>().orderByDesc("failed_at", "id").last("LIMIT " + limit))
        .stream()
        .map(d -> new DeadLetter(
            d.getEventId(), d.getSource(), d.getType(), d.getVersion(), d.getSubject(), d.getCorrelationId(),
            d.getTenantId(), d.getAttempts(), d.getReason(), d.getLastError(), d.getFailedAt()))
        .toList();
  }

  @Override
  public long countPending() {
    return outbox.selectCount(new QueryWrapper<OutboxRecord>().eq("sent", false));
  }

  @Override
  public long countDeadLetters() {
    return deadLetters.selectCount(null);
  }

  /** Through the record, so the driver's timestamp conversion matches the one used when writing. */
  @Override
  public Optional<Instant> oldestPendingCreatedAt() {
    return outbox
        .selectList(new QueryWrapper<OutboxRecord>().select("created_at").eq("sent", false).orderByAsc("created_at").last("LIMIT 1"))
        .stream()
        .findFirst()
        .map(OutboxRecord::getCreatedAt);
  }


  @Override
  public int deleteSentBefore(Instant sentBefore, int limit) {
    List<Object> ids =
        outbox.selectObjs(
            new QueryWrapper<OutboxRecord>()
                .select("id")
                .eq("sent", true)
                .lt("sent_at", sentBefore)
                .last("LIMIT " + limit));
    return ids.isEmpty() ? 0 : outbox.deleteByIds(ids);
  }

  /**
   * Portable across vendors (no DELETE ... LIMIT): deletes up to the {@code limit}-th oldest timestamp, ties included,
   * skipping the records of a message still dead-lettered.
   */
  @Override
  public int deleteInboxBefore(Instant processedBefore, int limit) {
    List<InboxRecord> oldest =
        inbox.selectList(
            deletable(processedBefore)
                .select("processed_at")
                .orderByAsc("processed_at")
                .last("LIMIT " + limit));
    if (oldest.isEmpty()) {
      return 0;
    }
    Instant bound = oldest.get(oldest.size() - 1).getProcessedAt();
    return inbox.delete(deletable(processedBefore).le("processed_at", bound));
  }

  private static QueryWrapper<InboxRecord> deletable(Instant processedBefore) {
    return new QueryWrapper<InboxRecord>()
        .lt("processed_at", processedBefore)
        .notExists("SELECT 1 FROM persimmon_dead_letter d WHERE d.event_id = persimmon_inbox.message_key");
  }

  @Override
  public boolean seenBefore(String consumer, String source, String messageKey, Instant now) {
    boolean seen = seen(consumer, source, messageKey);
    if (!seen) {
      inbox.insert(new InboxRecord(consumer, source, messageKey, now));
    }
    return seen;
  }

  @Override
  public boolean seen(String consumer, String source, String messageKey) {
    return inbox.exists(
        new QueryWrapper<InboxRecord>().eq("consumer", consumer).eq("source", source).eq("message_key", messageKey));
  }

  /** Unsent, with no need to say so: {@link #markSent} takes the token off. */
  private static UpdateWrapper<OutboxRecord> held(String eventId, String token) {
    return new UpdateWrapper<OutboxRecord>().eq("event_id", eventId).eq("lease_token", token);
  }

  private static UpdateWrapper<OutboxRecord> unleased(UpdateWrapper<OutboxRecord> wrapper) {
    return wrapper.set("lease_token", null).set("lease_until", null);
  }

  private static void copy(OutboxMessage m, OutboxRecord row) {
    row.setEventId(m.eventId());
    row.setSource(m.source());
    row.setType(m.type());
    row.setVersion(m.version());
    row.setPayload(m.payload());
    row.setOccurredAt(m.occurredAt());
    row.setSubject(m.subject());
    row.setCorrelationId(m.correlationId());
    row.setCausationId(m.causationId());
    row.setDestination(m.destination());
    row.setTenantId(m.tenantId());
    row.setTraceparent(m.traceparent());
    row.setTracestate(m.tracestate());
  }

  private static void copy(OutboxMessage m, DeadLetterRecord row) {
    row.setEventId(m.eventId());
    row.setSource(m.source());
    row.setType(m.type());
    row.setVersion(m.version());
    row.setPayload(m.payload());
    row.setOccurredAt(m.occurredAt());
    row.setSubject(m.subject());
    row.setCorrelationId(m.correlationId());
    row.setCausationId(m.causationId());
    row.setDestination(m.destination());
    row.setTenantId(m.tenantId());
    row.setTraceparent(m.traceparent());
    row.setTracestate(m.tracestate());
  }

  private static OutboxMessage toMessage(OutboxRecord r) {
    return new OutboxMessage(
        r.getEventId(), r.getSource(), r.getType(), r.getVersion(), r.getPayload(), r.getOccurredAt(),
        r.getSubject(), r.getCorrelationId(), r.getCausationId(), r.getDestination(), r.getTenantId(),
        r.getTraceparent(), r.getTracestate(), r.getAttempts(), r.getCreatedAt());
  }
}
