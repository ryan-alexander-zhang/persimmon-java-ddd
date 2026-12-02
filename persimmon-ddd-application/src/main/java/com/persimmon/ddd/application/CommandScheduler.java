package com.persimmon.ddd.application;

import java.time.Instant;

/**
 * Sends a command later, durably. The scheduled row commits with the caller's transaction and is
 * sent when due, at least once, under the caller's tenant, correlation id and trace; a failing
 * handler is retried, then dead-lettered, like an integration event. The handler decides whether
 * the command still applies when it arrives, so a deadline that has become moot is a no-op.
 */
public interface CommandScheduler {
  /** With no subject: ordered against nothing, so it may run beside any other row. */
  default void schedule(Command<?> command, Instant at, CommandContext context) {
    schedule(command, at, context, null);
  }

  /**
   * With a {@code subject}, the id of the aggregate the command changes (the subject its integration
   * events carry), the command joins that subject's queue when it falls due: it runs after every row
   * of the subject written before then, and no later row of the subject runs beside it. The queue
   * follows the order rows are written in, so the transactions writing one subject's rows must not
   * overlap; they don't when each changes that aggregate, whose version makes them one after another.
   */
  void schedule(Command<?> command, Instant at, CommandContext context, String subject);
}
