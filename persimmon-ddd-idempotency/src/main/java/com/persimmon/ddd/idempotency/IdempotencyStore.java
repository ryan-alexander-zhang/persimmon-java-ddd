package com.persimmon.ddd.idempotency;

import java.time.Duration;
import java.util.Map;

/** Shared state behind the filter; one row per (tenant, principal, key). */
public interface IdempotencyStore {
  record Key(String tenant, String principal, String value) {}

  record StoredResponse(int status, byte[] body, Map<String, String> headers) {}

  sealed interface Claim {
    record Won(String token) implements Claim {}

    record InProgress() implements Claim {}

    record OutcomeUnknown() implements Claim {}

    record Mismatch() implements Claim {}

    record Replay(StoredResponse response) implements Claim {}
  }

  /**
   * Takes an unused key under the caller's {@code token}, which {@link Claim.Won} returns. A key
   * within its lease is in progress; past it, a TAKEN key's outcome is unknown, and a PENDING one,
   * whose command certainly did not commit, is retaken when {@code retakeExpiredPending} and has an
   * unknown outcome otherwise. The caller mints the token so it can release a claim whose
   * acknowledgement was lost.
   */
  Claim claim(Key key, String fingerprint, Duration lease, String token, boolean retakeExpiredPending);

  /** {@link #claim(Key, String, Duration, String, boolean)} that never retakes an expired PENDING key. */
  default Claim claim(Key key, String fingerprint, Duration lease, String token) {
    return claim(key, fingerprint, lease, token, false);
  }

  /**
   * Marks the key TAKEN in the caller's transaction; throws {@link IllegalStateException} when it is
   * no longer PENDING or TAKEN under {@code token}.
   */
  void markTaken(Key key, String token);

  /** Saves the owning claim's response, PENDING or TAKEN, even after its lease; throws if ownership was lost. */
  void complete(Key key, String token, StoredResponse response, Duration ttl);

  /** Releases only the owning pending claim, when its outcome is known to permit another execution. */
  void abandon(Key key, String token);

  /** Deletes expired completed responses; pending outcomes are never purged. Returns rows actually deleted. */
  int deleteExpired(int limit);
}
