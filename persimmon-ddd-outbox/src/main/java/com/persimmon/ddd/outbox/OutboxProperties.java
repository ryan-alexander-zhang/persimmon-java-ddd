package com.persimmon.ddd.outbox;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code persimmon.ddd.outbox.*}. */
@ConfigurationProperties("persimmon.ddd.outbox")
public record OutboxProperties(
    /* Rows one OutboxRelay.relay() call leases; the poller leases at most this many at once too. */
    @DefaultValue("100") int batchSize,
    /* Threads the poller delivers rows on, one row each; a slow row holds only its own. More than one runs rows of different subjects at once. */
    @DefaultValue("1") int workers,
    /* Attempts before a transient failure is dead-lettered. */
    @DefaultValue("10") int maxAttempts,
    /* How long after it fell due a row this instance has no class for is left to instances that have one, before it is dead-lettered: longer than a rollout, old instances included, takes. */
    @DefaultValue("15m") Duration unknownTypeWait,
    /* Pause between polls. */
    @DefaultValue("1s") Duration pollDelay,
    /* How long a claimed row stays invisible to other instances without renewal: the wait before another instance takes over the rows of one that died. The poller renews it while a row is delivered. Wall-clock time. */
    @DefaultValue("5m") Duration lease,
    /* A delivery running longer than this is logged and counted as persimmon.outbox.stuck; give handlers timeouts shorter than it. */
    @DefaultValue("5m") Duration stuckAfter,
    /* How long stopping the poller waits for running rows; one still running after it is delivered again once its lease runs out. */
    @DefaultValue("30s") Duration shutdownTimeout,
    @DefaultValue Retry retry,
    @DefaultValue Cleanup cleanup,
    /* Event type (exact, or a prefix ending in '*' such as "ordering.*") -> external destination. Unrouted types stay in process. */
    @DefaultValue Map<String, String> routes) {
  /** Exact match first, then the longest {@code prefix*} that matches; null when none does. */
  public String destinationFor(String type) {
    if (routes.containsKey(type)) {
      return routes.get(type);
    }
    return routes.entrySet().stream()
        .filter(e -> e.getKey().endsWith("*") && type.startsWith(e.getKey().substring(0, e.getKey().length() - 1)))
        .max(java.util.Comparator.comparingInt(e -> e.getKey().length()))
        .map(Map.Entry::getValue)
        .orElse(null);
  }

  public record Retry(@DefaultValue("1s") Duration baseBackoff, @DefaultValue("1m") Duration maxBackoff) {}

  /* Deletes sent rows older than retention and inbox records older than inboxRetention; off unless enabled. */
  public record Cleanup(
      @DefaultValue("false") boolean enabled,
      @DefaultValue("7d") Duration retention,
      /* Must outlive the longest possible redelivery (a broker's retention); the inbox is the only dedup. A dead letter's records stay until it is replayed or discarded. */
      @DefaultValue("30d") Duration inboxRetention,
      @DefaultValue("500") int batchSize,
      @DefaultValue("1h") Duration pollDelay) {}
}
