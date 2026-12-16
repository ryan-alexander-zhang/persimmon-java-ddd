package com.persimmon.ddd.client;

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
    if (failure.status() == 0) return name + " got no answer";
    return name + " answered " + failure.status() + (failure.code() == null ? "" : " " + failure.code());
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

  /** Every member of the problem document, for those a context adds beside these. */
  public Map<String, Object> problem() {
    return failure.problem();
  }
}
