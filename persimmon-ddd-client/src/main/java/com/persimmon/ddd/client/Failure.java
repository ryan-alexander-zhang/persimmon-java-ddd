package com.persimmon.ddd.client;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a call that did not succeed left behind, handed to a context client's exception.
 *
 * @param operation the operation the context client names the call by
 * @param status the status answered; 0 where no answer came
 * @param code the problem's {@code code}; null where it carried none
 * @param detail the problem's {@code detail}; null where it carried none
 * @param errors the problem's {@code errors}, the fields at fault; empty where it listed none
 * @param problem every member of the problem document; empty where the answer was not one
 * @param retryAfter the answer's Retry-After in whole seconds; null where it sent none
 * @param cause why no answer came; null where one did
 * @param attempts the attempts made, the last one's answer or its absence being this failure
 * @param outcomeUnknown for a write, whether it may have taken effect: an attempt was sent with no answer, or answered
 *     a 5xx other than 503, or 409 {@code idempotency.in-progress} or {@code idempotency.result-unknown}; false for a
 *     read
 */
public record Failure(
    String operation,
    int status,
    String code,
    String detail,
    List<FieldError> errors,
    Map<String, Object> problem,
    Duration retryAfter,
    Throwable cause,
    int attempts,
    boolean outcomeUnknown) {
  public Failure {
    errors = errors == null ? List.of() : List.copyOf(errors);
    // Not Map.copyOf: a problem member may be JSON null.
    problem = problem == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(problem));
  }
}
