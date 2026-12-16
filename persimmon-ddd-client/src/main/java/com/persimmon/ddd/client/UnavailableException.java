package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.Optional;

/**
 * The service could not answer (any 5xx) or no answer came at all. Whether the call took effect is not known, and
 * nothing was retried: what to do next is the caller's.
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
