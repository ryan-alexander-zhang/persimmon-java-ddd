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
    /* Path patterns, in the same syntax, where the 503 for a claim the store cannot take carries the code the handler's own 503 would carry, whatever unavailable-code says. */
    @DefaultValue List<String> handlerUnavailableCodePaths,
    /* The code of the 503 for a claim the store cannot take. Blank: the code the handler's own 503 would carry (persimmon.ddd.web.unavailable.codes / code), idempotency.unavailable when none is configured. */
    @DefaultValue("idempotency.unavailable") String unavailableCode) {}
