package com.persimmon.ddd.client;

/** The service answered and refused the call: any status that is neither 2xx nor 5xx. */
public class RefusedException extends ContextClientException {
  public RefusedException(Failure failure) {
    super(failure);
  }
}
