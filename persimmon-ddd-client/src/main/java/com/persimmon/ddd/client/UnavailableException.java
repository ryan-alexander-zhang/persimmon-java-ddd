package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.Optional;

/**
 * The service could not answer (a 5xx, or 409 {@code idempotency.in-progress} or {@code idempotency.result-unknown})
 * or no answer came at all, after the attempts the client's retry rules allowed. {@link #outcomeUnknown()} says
 * whether a write may have taken effect; {@link #retryAfter()} is the last Retry-After sent.
 */
public class UnavailableException extends ContextClientException {
  private final Duration retryAfter;

  public UnavailableException(Failure failure) {
    super(failure);
    this.retryAfter = failure.retryAfter();
  }

  /** How long to wait before calling again, as the answer's Retry-After gives it. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
