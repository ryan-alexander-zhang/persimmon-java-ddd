package com.persimmon.ddd.client;

import java.time.Duration;

/**
 * A context client's own defaults, for the values its context needs otherwise than the core's (Sales Credit's 75 s
 * read and 80 s deadline); a value left null keeps the core's, or the shared prefix's. They are replaced in turn by
 * what is bound under the context's own prefix.
 *
 * @param sharedPrefix a prefix whose values replace the core's defaults, shared by several context clients, such as
 *     {@code acme.clients}; null where there is none
 */
public record ClientDefaults(
    String sharedPrefix,
    Duration connectTimeout,
    Duration readTimeout,
    Duration deadline,
    Integer maxAttempts,
    Duration initialBackoff,
    Duration maxBackoff,
    Duration connectionAcquireTimeout,
    Integer maxConnections,
    Duration idleTimeout,
    Duration connectionTtl) {

  public static ClientDefaults none() {
    return new ClientDefaults(null, null, null, null, null, null, null, null, null, null, null);
  }

  public ClientDefaults withSharedPrefix(String value) {
    return new ClientDefaults(value, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withConnectTimeout(Duration value) {
    return new ClientDefaults(sharedPrefix, value, readTimeout, deadline, maxAttempts, initialBackoff, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withReadTimeout(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, value, deadline, maxAttempts, initialBackoff, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withDeadline(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, value, maxAttempts, initialBackoff, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withMaxAttempts(Integer value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, value, initialBackoff, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withInitialBackoff(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, value, maxBackoff,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withMaxBackoff(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff, value,
        connectionAcquireTimeout, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withConnectionAcquireTimeout(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff,
        maxBackoff, value, maxConnections, idleTimeout, connectionTtl);
  }

  public ClientDefaults withMaxConnections(Integer value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff,
        maxBackoff, connectionAcquireTimeout, value, idleTimeout, connectionTtl);
  }

  public ClientDefaults withIdleTimeout(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff,
        maxBackoff, connectionAcquireTimeout, maxConnections, value, connectionTtl);
  }

  public ClientDefaults withConnectionTtl(Duration value) {
    return new ClientDefaults(sharedPrefix, connectTimeout, readTimeout, deadline, maxAttempts, initialBackoff,
        maxBackoff, connectionAcquireTimeout, maxConnections, idleTimeout, value);
  }
}
