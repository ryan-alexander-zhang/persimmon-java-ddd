package com.persimmon.ddd.application;

/**
 * Marks a request's pending idempotency key taken, in the transaction of the outermost command that commits under
 * it, so the mark commits exactly when the command does.
 */
public interface IdempotencyKeys {
  /**
   * Marks the key taken in the current transaction.
   *
   * @throws IllegalStateException when the key is no longer pending or taken under this token: another request took
   *     it over, and the transaction must not commit
   */
  void markTaken(RequestOutcome.PendingKey key);
}
