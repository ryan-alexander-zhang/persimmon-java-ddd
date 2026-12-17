package com.persimmon.ddd.idempotency;

import com.persimmon.ddd.application.IdempotencyKeys;
import com.persimmon.ddd.application.RequestOutcome.PendingKey;
import com.persimmon.ddd.idempotency.IdempotencyStore.Key;

/** Marks keys TAKEN through the store, in the transaction of the command that commits under them. */
public class StoreIdempotencyKeys implements IdempotencyKeys {
  private final IdempotencyStore store;

  public StoreIdempotencyKeys(IdempotencyStore store) {
    this.store = store;
  }

  @Override
  public void markTaken(PendingKey key) {
    store.markTaken(new Key(key.tenant(), key.principal(), key.value()), key.token());
  }
}
