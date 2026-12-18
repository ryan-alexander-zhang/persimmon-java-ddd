package com.persimmon.ddd.client;

/**
 * The service could not answer (a 5xx, or 409 {@code idempotency.in-progress} or {@code idempotency.result-unknown})
 * or no answer came at all, after the attempts the client's retry rules allowed. {@link #outcomeUnknown()} says
 * whether a write may have taken effect; {@link #retryAfter()} is the last Retry-After sent.
 */
public class UnavailableException extends ContextClientException {
  public UnavailableException(Failure failure) {
    super(failure);
  }
}
