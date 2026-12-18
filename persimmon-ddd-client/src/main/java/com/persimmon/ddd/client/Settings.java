package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.function.Function;
import org.springframework.boot.context.properties.bind.Binder;

/** A client's resolved values: the core's defaults, the shared prefix, the context client's defaults, its prefix. */
record Settings(
    Duration connectTimeout,
    Duration readTimeout,
    Duration deadline,
    int maxAttempts,
    Duration initialBackoff,
    Duration maxBackoff,
    Duration connectionAcquireTimeout,
    int maxConnections,
    Duration idleTimeout,
    Duration connectionTtl) {

  static final Settings CORE = new Settings(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(15), 3,
      Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ofSeconds(2), 50, Duration.ofSeconds(30),
      Duration.ofMinutes(5));

  /** The core's defaults, replaced by the shared prefix, the context client's defaults and the context's prefix. */
  static Settings resolve(Binder binder, String prefix, ClientDefaults defaults) {
    Settings settings = CORE;
    if (defaults.sharedPrefix() != null) settings = settings.boundUnder(binder, defaults.sharedPrefix());
    settings = settings.over(defaults);
    settings = settings.boundUnder(binder, prefix);
    settings.check(IllegalStateException::new);
    return settings;
  }

  Settings with(CallOptions options) {
    Settings settings = new Settings(or(options.connectTimeout(), connectTimeout), or(options.readTimeout(), readTimeout),
        or(options.deadline(), deadline), or(options.maxAttempts(), maxAttempts),
        or(options.initialBackoff(), initialBackoff), or(options.maxBackoff(), maxBackoff),
        or(options.connectionAcquireTimeout(), connectionAcquireTimeout), maxConnections, idleTimeout, connectionTtl);
    settings.check(IllegalArgumentException::new);
    return settings;
  }

  private Settings over(ClientDefaults defaults) {
    return new Settings(or(defaults.connectTimeout(), connectTimeout), or(defaults.readTimeout(), readTimeout),
        or(defaults.deadline(), deadline), or(defaults.maxAttempts(), maxAttempts),
        or(defaults.initialBackoff(), initialBackoff), or(defaults.maxBackoff(), maxBackoff),
        or(defaults.connectionAcquireTimeout(), connectionAcquireTimeout), or(defaults.maxConnections(), maxConnections),
        or(defaults.idleTimeout(), idleTimeout), or(defaults.connectionTtl(), connectionTtl));
  }

  private Settings boundUnder(Binder binder, String prefix) {
    return new Settings(duration(binder, prefix, "connect-timeout", connectTimeout),
        duration(binder, prefix, "read-timeout", readTimeout), duration(binder, prefix, "deadline", deadline),
        binder.bind(prefix + ".max-attempts", Integer.class).orElse(maxAttempts),
        duration(binder, prefix, "initial-backoff", initialBackoff), duration(binder, prefix, "max-backoff", maxBackoff),
        duration(binder, prefix, "connection-acquire-timeout", connectionAcquireTimeout),
        binder.bind(prefix + ".max-connections", Integer.class).orElse(maxConnections),
        duration(binder, prefix, "idle-timeout", idleTimeout),
        duration(binder, prefix, "connection-ttl", connectionTtl));
  }

  private void check(Function<String, RuntimeException> refused) {
    if (maxAttempts < 1) throw refused.apply("max-attempts must be at least 1, not " + maxAttempts);
    if (maxConnections < 1) throw refused.apply("max-connections must be above zero, not " + maxConnections);
    positive(refused, "connect-timeout", connectTimeout);
    positive(refused, "read-timeout", readTimeout);
    positive(refused, "deadline", deadline);
    positive(refused, "initial-backoff", initialBackoff);
    positive(refused, "max-backoff", maxBackoff);
    positive(refused, "connection-acquire-timeout", connectionAcquireTimeout);
    positive(refused, "idle-timeout", idleTimeout);
    positive(refused, "connection-ttl", connectionTtl);
    if (initialBackoff.compareTo(maxBackoff) > 0) {
      throw refused.apply("initial-backoff " + initialBackoff + " is above max-backoff " + maxBackoff);
    }
  }

  private static void positive(Function<String, RuntimeException> refused, String name, Duration value) {
    if (value.isZero() || value.isNegative()) throw refused.apply(name + " must be above zero, not " + value);
  }

  private static Duration duration(Binder binder, String prefix, String name, Duration otherwise) {
    return binder.bind(prefix + "." + name, Duration.class).orElse(otherwise);
  }

  private static <T> T or(T value, T otherwise) {
    return value != null ? value : otherwise;
  }
}
