package com.persimmon.ddd.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Leases due rows and delivers each: dispatch it, then mark it sent, schedule a retry, leave it to
 * an instance that knows its type or dead-letter it, each only while its lease is still this
 * relay's. Several instances, and several threads of one, lease at once and get disjoint rows,
 * never two of one subject. Leases run on the wall clock; while a row is held, {@link
 * #renewLeases()} (the poller calls it) keeps its lease, so only a dead instance's rows free
 * themselves, once the lease runs out.
 */
public class OutboxRelay {
  private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

  /** The rows one claim leased, all under {@code token}. */
  public record Claim(String token, List<OutboxMessage> rows) {}

  private static final class Running {
    final String eventId;
    final String type;
    final Instant since;
    volatile boolean reported;

    Running(String eventId, String type, Instant since) {
      this.eventId = eventId;
      this.type = type;
      this.since = since;
    }
  }

  private final OutboxStore store;
  private final OutboxDispatcher dispatcher;
  private final FailureClassifier failures;
  private final RetryBackoff backoff;
  private final Clock clock;
  private final Clock leases;
  private final OutboxProperties properties;
  private final TraceContextCarrier traces;
  private final OutboxMetrics metrics;
  /** Lease token to the rows of its claim not yet delivered; renewed while present. */
  private final Map<String, Integer> held = new ConcurrentHashMap<>();
  private final Map<String, Running> running = new ConcurrentHashMap<>();

  public OutboxRelay(
      OutboxStore store,
      OutboxDispatcher dispatcher,
      FailureClassifier failures,
      RetryBackoff backoff,
      Clock clock,
      OutboxProperties properties,
      TraceContextCarrier traces,
      OutboxMetrics metrics) {
    this(store, dispatcher, failures, backoff, clock, properties, traces, metrics, Clock.systemUTC());
  }

  /** {@code clock} decides what is due and stamps rows; {@code leases} is the wall clock leases run on. */
  public OutboxRelay(
      OutboxStore store,
      OutboxDispatcher dispatcher,
      FailureClassifier failures,
      RetryBackoff backoff,
      Clock clock,
      OutboxProperties properties,
      TraceContextCarrier traces,
      OutboxMetrics metrics,
      Clock leases) {
    this.store = store;
    this.dispatcher = dispatcher;
    this.failures = failures;
    this.backoff = backoff;
    this.clock = clock;
    this.properties = properties;
    this.traces = traces;
    this.metrics = metrics;
    this.leases = leases;
  }

  /** One batch of up to {@code batch-size} rows, delivered on this thread; returns how many were claimed. */
  public int relay() {
    Claim claim = claim(properties.batchSize());
    try {
      claim.rows().forEach(row -> deliver(row, claim.token()));
    } finally {
      held.remove(claim.token());
    }
    return claim.rows().size();
  }

  /** Leases up to {@code limit} due rows to this relay. */
  public Claim claim(int limit) {
    String token = UUID.randomUUID().toString();
    Instant wall = leases.instant();
    List<OutboxMessage> rows =
        store.claim(clock.instant(), wall, properties.maxAttempts(), limit, token, wall.plus(properties.lease()));
    if (!rows.isEmpty()) {
      held.put(token, rows.size());
    }
    return new Claim(token, rows);
  }

  /** Delivers one row leased under {@code token}: sent, retried later, or dead-lettered. */
  public void deliver(OutboxMessage message, String token) {
    String key = token + " " + message.eventId();
    running.put(key, new Running(message.eventId(), message.type(), leases.instant()));
    try {
      deliverHeld(message, token);
    } finally {
      running.remove(key);
      held.computeIfPresent(token, (t, left) -> left > 1 ? left - 1 : null);
    }
  }

  /** Every {@code lease / 3}, at least a second: often enough that a renewal missed now and then never lets a lease run out. */
  public Duration renewEvery() {
    Duration third = properties.lease().dividedBy(3);
    return third.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : third;
  }

  /**
   * Reports, once each, deliveries running longer than {@code stuck-after}, then extends the lease of
   * every row this relay still holds. A delivery that never returns keeps its row, and so its
   * subject, until this instance stops: give handlers timeouts.
   */
  public void renewLeases() {
    Instant wall = leases.instant();
    for (Running delivery : running.values()) {
      Duration took = Duration.between(delivery.since, wall);
      if (!delivery.reported && took.compareTo(properties.stuckAfter()) > 0) {
        delivery.reported = true;
        metrics.stuck(delivery.type);
        log.warn(
            "outbox delivery of {} ({}) has run for {}s; its row and its subject wait until it returns or this"
                + " instance stops. Give the handler a timeout, or restart the instance to hand the row on",
            delivery.eventId, delivery.type, took.toSeconds());
      }
    }
    store.renew(Set.copyOf(held.keySet()), wall.plus(properties.lease()));
  }

  private void deliverHeld(OutboxMessage message, String token) {
    try {
      if (message.destination() != null && !dispatcher.reachesExternalTargets()) {
        throw new PermanentDispatchException(
            message.type() + " is destined for '" + message.destination() + "' but the active"
                + " dispatcher stays in process; add the messaging module for that transport");
      }
      long started = System.nanoTime();
      dispatch(message);
      metrics.dispatched(message.type(), Duration.ofNanos(System.nanoTime() - started));
    } catch (UnknownTypeException e) {
      leaveToAnotherVersion(message, token, e);
      return;
    } catch (RuntimeException | Error e) { // an Error left to escape is never counted, so its row comes back for ever
      handleFailure(message, token, e);
      return;
    }
    if (!store.markSent(message.eventId(), token, clock.instant())) {
      lostLease(message, "delivered");
    }
  }

  private void lostLease(OutboxMessage message, String outcome) {
    log.warn("outbox row {} was {} after another worker took over its lease; that worker settles it", message.eventId(), outcome);
  }

  /** Under the writer's trace as a child span, and with its correlation id on the MDC. */
  private void dispatch(OutboxMessage message) {
    MDC.put("correlationId", message.correlationId());
    try {
      traces.restore(
          message.traceparent(),
          message.tracestate(),
          "outbox.dispatch " + message.type(),
          () -> {
            dispatcher.dispatch(message);
            return null;
          });
    } finally {
      MDC.remove("correlationId");
    }
  }

  /**
   * During a rollout two versions share the table, and only the new one has a class for what it
   * added. The row goes back for it to take, at first for a moment, then each time for as long again
   * as it has waited; only past {@code unknown-type-wait} is this a failure like any other.
   */
  private void leaveToAnotherVersion(OutboxMessage message, String token, UnknownTypeException unknown) {
    Instant now = clock.instant();
    Duration waited = Duration.between(message.createdAt(), now);
    if (waited.compareTo(properties.unknownTypeWait()) >= 0) {
      handleFailure(message, token, unknown);
      return;
    }
    Duration delay = backoff.clamp(waited);
    if (!store.putBack(message.eventId(), token, now.plus(delay))) {
      lostLease(message, "put back");
      return;
    }
    metrics.retried(message.type());
    log.warn(
        "outbox row {} is left to an instance that knows its type: {}. Tried again in {}ms, dead-lettered once it"
            + " has waited {}",
        message.eventId(), unknown.getMessage(), delay.toMillis(), properties.unknownTypeWait());
  }

  private void handleFailure(OutboxMessage message, String token, Throwable error) {
    int attempts = message.attempts() + 1;
    OutboxStore.DeadLetterReason reason = null;
    if (failures.isPermanent(error)) {
      reason = OutboxStore.DeadLetterReason.PERMANENT;
    } else if (attempts >= properties.maxAttempts()) {
      reason = OutboxStore.DeadLetterReason.RETRIES_EXHAUSTED;
    }
    if (reason == null) {
      Duration delay = backoff.nextDelay(attempts);
      if (!store.scheduleRetry(message.eventId(), token, clock.instant().plus(delay))) {
        lostLease(message, "failed");
        return;
      }
      metrics.retried(message.type());
      log.warn(
          "outbox dispatch of {} failed, retry {}/{} in {}ms",
          message.eventId(), attempts, properties.maxAttempts(), delay.toMillis(), error);
      return;
    }
    if (!store.deadLetter(message, token, attempts, reason, summarize(error), clock.instant())) {
      lostLease(message, "failed");
      return;
    }
    metrics.deadLettered(message.type(), reason);
    log.error("outbox dispatch of {} dead-lettered: {}", message.eventId(), reason, error);
  }

  static String summarize(Throwable error) {
    StringBuilder text = new StringBuilder();
    for (Throwable cause = error; cause != null && text.length() < 2000; cause = cause.getCause()) {
      if (!text.isEmpty()) {
        text.append(" <- ");
      }
      text.append(cause.getClass().getName()).append(": ").append(cause.getMessage());
      if (cause.getCause() == cause) {
        break;
      }
    }
    for (Throwable other : error.getSuppressed()) {
      text.append(" ; ").append(other.getClass().getName()).append(": ").append(other.getMessage());
    }
    return text.length() > 2000 ? text.substring(0, 2000) : text.toString();
  }
}
