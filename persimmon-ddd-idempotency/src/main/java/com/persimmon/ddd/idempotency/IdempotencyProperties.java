package com.persimmon.ddd.idempotency;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/** {@code persimmon.ddd.idempotency.*}. */
@ConfigurationProperties("persimmon.ddd.idempotency")
public record IdempotencyProperties(
    @DefaultValue("true") boolean enabled,
    @DefaultValue("Idempotency-Key") String header,
    /* How long a stored response is replayed. */
    @DefaultValue("24h") Duration ttl,
    /* After this wait, a pending claim reports an unknown outcome; it still blocks execution. */
    @DefaultValue("1m") Duration lease,
    /* Reject unsafe requests that carry no key. */
    @DefaultValue("false") boolean requireKey,
    @DefaultValue({"POST", "PUT", "PATCH", "DELETE"}) List<String> methods,
    @DefaultValue("1MB") DataSize maxBodySize,
    /* Response headers replayed besides Content-Type, Location, ETag and Content-Language. */
    @DefaultValue List<String> replayedHeaders,
    /* Request headers that are part of "the same request": a different value under the same key is 422. */
    @DefaultValue List<String> fingerprintHeaders,
    /* Request headers that scope the key: another value of one is another key, which runs on its own. */
    @DefaultValue List<String> keyScopeHeaders,
    /* The filter's order. After Spring Security's filter chain (-100) by default, so the key is scoped by the authenticated principal; an app that authenticates in a filter of its own orders that filter before this. */
    @DefaultValue("-90") int filterOrder,
    /* Path patterns (Spring MVC's syntax, e.g. /integration/**) the filter applies to, without the context path; none listed, every path. A request outside them passes through untouched, key or not, and require-key does not apply to it. */
    @DefaultValue List<String> paths,
    /* Path patterns, in the same syntax, where an unsafe request without a key is refused (400 idempotency.key-required) even with require-key off. A listed path is in scope even when paths does not cover it. */
    @DefaultValue List<String> requireKeyPaths,
    /* Path patterns, in the same syntax, where unavailable-code applies; none listed, every path. */
    @DefaultValue List<String> unavailableCodePaths,
    /* The code of the 503 for a claim the store cannot take, on unavailable-code-paths. Blank (the default), or outside them: the code the handler's own 503 would carry (persimmon.ddd.web.unavailable.codes / code), idempotency.unavailable when none is configured. */
    String unavailableCode,
    /* Routes with key-scope and fingerprint headers of their own, in place of the lists above. The first whose paths match decides; a request matching none uses key-scope-headers and fingerprint-headers. Each entry's paths are in scope even when paths does not cover them. */
    @DefaultValue List<Scope> scopes) {

  /** Paths (Spring MVC's syntax, without the context path) whose keys are scoped, and whose requests compared, by headers of their own. */
  public record Scope(
      @DefaultValue List<String> paths,
      @DefaultValue List<String> keyScopeHeaders,
      @DefaultValue List<String> fingerprintHeaders) {}
}
