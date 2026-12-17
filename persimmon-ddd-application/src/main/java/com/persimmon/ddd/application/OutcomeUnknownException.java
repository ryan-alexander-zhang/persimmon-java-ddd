package com.persimmon.ddd.application;

import com.persimmon.ddd.core.ErrorCategory;
import com.persimmon.ddd.core.ErrorCode;

/**
 * The operation may or may not have taken effect: a handler's store failed after it made an effect outside the
 * store, or a commit failed once its handler returned. Answered 500 {@value #CODE} whatever its causes, a lost
 * connection among them; the caller reads the outcome before sending the operation again. Never retried here.
 */
public class OutcomeUnknownException extends ApplicationException {
  public static final String CODE = "store.outcome-unknown";

  private static final ErrorCode OUTCOME_UNKNOWN = new ErrorCode() {
    @Override
    public String code() {
      return CODE;
    }

    @Override
    public ErrorCategory category() {
      return ErrorCategory.UNEXPECTED;
    }
  };

  public OutcomeUnknownException(String message, Throwable cause) {
    super(OUTCOME_UNKNOWN, message, cause);
  }
}
