package com.persimmon.ddd.outbox;

import java.time.Duration;

/** What the relay reports; Micrometer when a {@code MeterRegistry} is present, nothing otherwise. */
public interface OutboxMetrics {
  void dispatched(String type, Duration took);

  void retried(String type);

  void deadLettered(String type, OutboxStore.DeadLetterReason reason);

  /** A delivery has run longer than {@code stuck-after}; reported once per delivery. */
  default void stuck(String type) {}

  OutboxMetrics NOOP =
      new OutboxMetrics() {
        @Override
        public void dispatched(String type, Duration took) {}

        @Override
        public void retried(String type) {}

        @Override
        public void deadLettered(String type, OutboxStore.DeadLetterReason reason) {}
      };
}
