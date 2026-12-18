package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.Optional;

/**
 * The service answered and refused the call: any 4xx but 409 {@code idempotency.in-progress} and
 * {@code idempotency.result-unknown}. A refusal is never retried; a 429's Retry-After is the caller's to honor.
 */
public class RefusedException extends ContextClientException {
  private final Duration retryAfter;

  public RefusedException(Failure failure) {
    super(failure);
    this.retryAfter = failure.retryAfter();
  }

  /** How long the service asks to wait before this is asked again, as a 429's Retry-After gives it. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }
}
