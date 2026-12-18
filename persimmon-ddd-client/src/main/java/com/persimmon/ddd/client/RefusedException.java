package com.persimmon.ddd.client;

/**
 * The service answered and refused the call: any 4xx but 409 {@code idempotency.in-progress} and
 * {@code idempotency.result-unknown}. A refusal is never retried; a 429's Retry-After is the caller's to honor.
 */
public class RefusedException extends ContextClientException {
  public RefusedException(Failure failure) {
    super(failure);
  }
}
