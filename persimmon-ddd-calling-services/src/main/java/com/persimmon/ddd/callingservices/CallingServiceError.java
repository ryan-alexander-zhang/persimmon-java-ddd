package com.persimmon.ddd.callingservices;

import com.persimmon.ddd.core.ErrorCategory;
import com.persimmon.ddd.core.ErrorCode;

public enum CallingServiceError implements ErrorCode {
  /** 401: the call's bearer credential is no calling service's. */
  UNAUTHENTICATED("calling-service.unauthenticated", ErrorCategory.UNAUTHORIZED),
  /** 403: its calling service may not call the handler's context. */
  NOT_PERMITTED("calling-service.not-permitted", ErrorCategory.FORBIDDEN);

  private final String code;
  private final ErrorCategory category;

  CallingServiceError(String code, ErrorCategory category) {
    this.code = code;
    this.category = category;
  }

  @Override
  public String code() {
    return code;
  }

  @Override
  public ErrorCategory category() {
    return category;
  }
}
