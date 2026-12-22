package com.persimmon.ddd.outbox;

import tools.jackson.core.JacksonException;

/** Decides whether a dispatch failure is worth retrying. Declare a bean to replace the default. */
@FunctionalInterface
public interface FailureClassifier {
  boolean isPermanent(Throwable error);

  /** Unreadable payloads, and types unknown past {@code unknown-type-wait}, never get better; everything else is retried. */
  FailureClassifier DEFAULT =
      error -> {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
          if (cause instanceof PermanentDispatchException || cause instanceof JacksonException) {
            return true;
          }
          if (cause.getCause() == cause) {
            break;
          }
        }
        return false;
      };
}
