package com.persimmon.ddd.application;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * What one request has done so far, bound to the request's thread by the web edge and never carried to another
 * thread: the idempotency key it holds pending, whether an outermost command committed, and whether a commit failed
 * (the handler having returned, so it may or may not have landed). The idempotency filter decides a key from it and
 * the web edge decides between 503 and 500.
 */
public final class RequestOutcome {
  private static final ThreadLocal<RequestOutcome> CURRENT = new ThreadLocal<>();

  private PendingKey pendingKey;
  private boolean committed;
  private boolean commitFailed;

  /** The record of the request on this thread; empty outside a request (a relayed message, a scheduled command). */
  public static Optional<RequestOutcome> current() {
    return Optional.ofNullable(CURRENT.get());
  }

  /** Runs {@code work} with a fresh record bound; the web edge calls it once per request. */
  public static <T> T runWith(RequestOutcome outcome, Supplier<T> work) {
    RequestOutcome previous = CURRENT.get();
    CURRENT.set(outcome);
    try {
      return work.get();
    } finally {
      if (previous == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(previous);
      }
    }
  }

  public Optional<PendingKey> pendingKey() {
    return Optional.ofNullable(pendingKey);
  }

  /** Set by the idempotency filter on a keyed path that no ResponseRetention decides. */
  public void pendingKey(PendingKey key) {
    this.pendingKey = key;
  }

  public boolean committed() {
    return committed;
  }

  public void markCommitted() {
    this.committed = true;
  }

  public boolean commitFailed() {
    return commitFailed;
  }

  public void markCommitFailed() {
    this.commitFailed = true;
  }

  /**
   * An idempotency key claimed and still pending, and the claim's token.
   *
   * @param tenant the key's tenant
   * @param principal the key's principal, as the filter scopes it
   * @param value the key as the client sent it
   * @param token the claim's token; a key retaken by another request has another
   */
  public record PendingKey(String tenant, String principal, String value, String token) {}
}
