package com.persimmon.ddd.idempotency;

import com.persimmon.ddd.idempotency.IdempotencyStore.StoredResponse;
import java.util.List;

/**
 * Decides an {@code Idempotency-Key} by its answer, on the paths it names only: for handlers whose effect is outside
 * any transaction (a relay to a provider), so no commit can mark the key. On those paths nothing marks the key,
 * {@link #retain} decides whether the answer settles it, and a key pending past its lease has an unknown outcome.
 * Elsewhere the key is TAKEN exactly when an outermost command commits under it, and that alone decides. A
 * retention naming no path, or two whose paths overlap, stop the application from starting.
 */
public interface ResponseRetention {
  /** Spring MVC path patterns, without the context path, that this retention decides. */
  List<String> paths();

  /** Whether the answer settles the key and is replayed; false releases it, so a repeat runs again. */
  boolean retain(StoredResponse response);
}
