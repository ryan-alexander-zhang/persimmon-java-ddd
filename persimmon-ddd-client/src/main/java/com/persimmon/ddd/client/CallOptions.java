package com.persimmon.ddd.client;

import java.time.Duration;

/**
 * One call's own values, given by {@link ContextClient#with(CallOptions)} on a copy of the client; a value left null
 * keeps the client's. Any value may be set, longer or shorter than the client's.
 */
public record CallOptions(
    Duration connectTimeout,
    Duration readTimeout,
    Duration deadline,
    Integer maxAttempts,
    Duration initialBackoff,
    Duration maxBackoff,
    Duration connectionAcquireTimeout) {

  public static CallOptions none() {
    return new CallOptions(null, null, null, null, null, null, null);
  }

  public CallOptions withConnectTimeout(Duration value) {
    return new CallOptions(value, readTimeout, deadline, maxAttempts, initialBackoff, maxBackoff, connectionAcquireTimeout);
  }

  public CallOptions withReadTimeout(Duration value) {
    return new CallOptions(connectTimeout, value, deadline, maxAttempts, initialBackoff, maxBackoff, connectionAcquireTimeout);
  }

  public CallOptions withDeadline(Duration value) {
    return new CallOptions(connectTimeout, readTimeout, value, maxAttempts, initialBackoff, maxBackoff, connectionAcquireTimeout);
  }

  public CallOptions withMaxAttempts(Integer value) {
    return new CallOptions(connectTimeout, readTimeout, deadline, value, initialBackoff, maxBackoff, connectionAcquireTimeout);
  }

  public CallOptions withInitialBackoff(Duration value) {
    return new CallOptions(connectTimeout, readTimeout, deadline, maxAttempts, value, maxBackoff, connectionAcquireTimeout);
  }

  public CallOptions withMaxBackoff(Duration value) {
    return new CallOptions(connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff, value, connectionAcquireTimeout);
  }

  public CallOptions withConnectionAcquireTimeout(Duration value) {
    return new CallOptions(connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff, maxBackoff, value);
  }
}
