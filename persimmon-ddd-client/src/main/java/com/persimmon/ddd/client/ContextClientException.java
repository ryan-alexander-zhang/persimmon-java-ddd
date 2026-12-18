package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The root of what a context client throws: {@link RefusedException} or {@link UnavailableException}, each subclassed
 * by the context client. The message names the type, the operation, the status and the code, never the detail, which
 * may carry the caller's own values.
 */
public abstract class ContextClientException extends RuntimeException {
  private final Failure failure;

  protected ContextClientException(Failure failure) {
    super(null, failure.cause());
    this.failure = failure;
  }

  @Override
  public String getMessage() {
    String name = getClass().getSimpleName() + ": " + failure.operation();
    String attempts = failure.attempts() > 1 ? " after " + failure.attempts() + " attempts" : "";
    if (failure.status() == 0) return name + " got no answer" + attempts;
    return name + " answered " + failure.status() + (failure.code() == null ? "" : " " + failure.code()) + attempts;
  }

  @Override
  public String toString() {
    return getMessage();
  }

  public String operation() {
    return failure.operation();
  }

  /** The status answered; 0 where no answer came. */
  public int status() {
    return failure.status();
  }

  public Optional<String> code() {
    return Optional.ofNullable(failure.code());
  }

  public Optional<String> detail() {
    return Optional.ofNullable(failure.detail());
  }

  public List<FieldError> errors() {
    return failure.errors();
  }

  /** The last Retry-After the service sent over the call's attempts: a 429's or a 503's. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(failure.retryAfter());
  }

  /** The attempts made. */
  public int attempts() {
    return failure.attempts();
  }

  /**
   * Whether a write may have taken effect: read its outcome before sending it again, under a new key above all. Always
   * false for a read; a refusal may carry it, when an earlier attempt of a keyed write was sent with no answer.
   */
  public boolean outcomeUnknown() {
    return failure.outcomeUnknown();
  }

  /** Every member of the problem document, for those a context adds beside these. */
  public Map<String, Object> problem() {
    return failure.problem();
  }
}
