package com.persimmon.ddd.idempotency;

import com.persimmon.ddd.idempotency.IdempotencyStore.StoredResponse;
import java.util.List;
import java.util.function.Predicate;

/** Retentions for tests of the answer-decided paths. */
final class Retentions {
  /** What every path did before keys were marked by commits (persimmon-ddd 0.1): keep all but 429 and 5xx. */
  static final Predicate<StoredResponse> ANSWER_DECIDES = response -> response.status() < 500 && response.status() != 429;

  private Retentions() {}

  /** A retention deciding every path by {@code rule}. */
  static ResponseRetention everywhere(Predicate<StoredResponse> rule) {
    return new ResponseRetention() {
      @Override
      public List<String> paths() {
        return List.of("/**");
      }

      @Override
      public boolean retain(StoredResponse response) {
        return rule.test(response);
      }
    };
  }
}
