package com.persimmon.ddd.web;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code persimmon.ddd.web.*}. */
@ConfigurationProperties("persimmon.ddd.web")
public record WebProperties(
    @DefaultValue RequestId requestId, @DefaultValue Unavailable unavailable, @DefaultValue TooLong tooLong) {
  /** The request id header; {@code enabled=false} removes the filter. */
  public record RequestId(
      @DefaultValue("true") boolean enabled, @DefaultValue("X-Request-Id") String header) {}

  /**
   * A 503 problem: {@code Retry-After} in whole seconds, and the {@code code} a failure the handler
   * recognises as an unavailable dependency carries (none by default). {@code codes} names one per
   * bounded context (the first package under the application's base package), keyed by context
   * name; a context not named there gets {@code code}.
   */
  /**
   * A 504 problem for a statement its own timeout cut, by bounded context: {@code codes} names the code per context,
   * and only a context named there answers 504; any other keeps the 503 of an unavailable dependency.
   */
  public record TooLong(@DefaultValue Map<String, String> codes) {}

  public record Unavailable(
      @DefaultValue("1s") Duration retryAfter, String code, @DefaultValue Map<String, String> codes) {}
}
