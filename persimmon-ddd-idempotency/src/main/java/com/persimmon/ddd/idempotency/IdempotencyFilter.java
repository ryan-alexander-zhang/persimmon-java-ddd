package com.persimmon.ddd.idempotency;

import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.databind.json.JsonMapper;
import com.persimmon.ddd.application.RequestOutcome;
import com.persimmon.ddd.application.TenantContext;
import com.persimmon.ddd.idempotency.IdempotencyStore.Claim;
import com.persimmon.ddd.idempotency.IdempotencyStore.Key;
import com.persimmon.ddd.idempotency.IdempotencyStore.StoredResponse;
import com.persimmon.ddd.web.ProblemCustomizer;
import com.persimmon.ddd.web.Problems;
import com.persimmon.ddd.web.UnavailableCodes;
import com.persimmon.ddd.web.UnavailableDependencies;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.PathContainer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * A request with an {@code Idempotency-Key} to one of the configured {@code paths} (every path when
 * none are) or {@code require-key-paths} runs once per (tenant, principal, key); without a key it
 * passes through unless {@code require-key} is on or its path is in {@code require-key-paths}, where
 * it is 400 {@code idempotency.key-required}. Declared
 * {@code key-scope-headers} narrow the principal, so another value of one is another key. "The same
 * request" is the same method, path, query, content type, body and declared
 * {@code fingerprint-headers}. A retry of the same request gets the stored response; a different
 * request under the same key is 422; a retry
 * while the first is still running is 409.
 *
 * <p>A key's outcome commits with the operation it keys: the claim, PENDING, commits on its own;
 * the request's outermost command marks it TAKEN in its own transaction, so the mark commits exactly
 * when the command does. After the answer the key is kept under TAKEN, kept under PENDING for a
 * 2xx, freed under PENDING for any other answer, and left PENDING after a commit that failed once its
 * handler returned. A repeat without a kept answer is 409 in-progress until the claim's lease ends;
 * after it, a TAKEN key is 409 result-unknown (its command committed: read its effect, never send
 * it under a new key) and a PENDING one is freed and the repeat runs. On the paths a {@link
 * ResponseRetention} names, nothing marks, the retention decides what is kept, and a key pending past
 * its lease is 409 result-unknown.
 *
 * <p>A claim that fails
 * because the store is unavailable is 503 with {@code Retry-After} and the code the handler's own 503
 * would carry ({@link UnavailableCodes}), {@code idempotency.unavailable} when none is configured;
 * {@code unavailable-code} names another code on {@code unavailable-code-paths} (every path when none
 * are listed).
 * The filter mints each claim's token, so a claim that threw (it may have landed) and a release
 * that failed go to the {@link ReleaseQueue}, which retries them: the request was not handed on.
 * A failure to keep the handler's answer leaves the claim as it stands and still sends that answer.
 */
public class IdempotencyFilter extends OncePerRequestFilter {
  private static final Logger log = LoggerFactory.getLogger(IdempotencyFilter.class);
  private static final Set<String> REPLAYED_HEADERS =
      Set.of("content-type", "location", "etag", "content-language");

  private final IdempotencyStore store;
  private final IdempotencyProperties properties;
  private final JsonMapper json;
  private final List<Retention> retentions;
  private final List<ProblemCustomizer> customizers;
  private final Set<String> methods;
  private final Set<String> replayedHeaders;
  private final List<String> fingerprintHeaders;
  private final List<String> keyScopeHeaders;
  private final UnavailableDependencies unavailable;
  private final ReleaseQueue releases;
  private final UnavailableCodes unavailableCodes;
  private final List<PathPattern> paths;
  private final List<PathPattern> requireKeyPaths;
  private final List<PathPattern> unavailableCodePaths;

  /** A {@link ResponseRetention} with its paths parsed. */
  private record Retention(ResponseRetention rule, List<PathPattern> paths) {}

  /** JDBC unavailability only, 1s {@code Retry-After}; nothing drains its {@link ReleaseQueue}. */
  public IdempotencyFilter(IdempotencyStore store, IdempotencyProperties properties, JsonMapper json,
      List<ResponseRetention> retentions, List<ProblemCustomizer> customizers) {
    this(store, properties, json, retentions, customizers, new UnavailableDependencies(t -> false, t -> null, Duration.ofSeconds(1)),
        new ReleaseQueue(store));
  }

  public IdempotencyFilter(IdempotencyStore store, IdempotencyProperties properties, JsonMapper json,
      List<ResponseRetention> retentions, List<ProblemCustomizer> customizers, UnavailableDependencies unavailable,
      ReleaseQueue releases) {
    this(store, properties, json, retentions, customizers, unavailable, releases, UnavailableCodes.fixed(null));
  }

  /** Refuses a retention that names no path, and two whose paths overlap. */
  public IdempotencyFilter(IdempotencyStore store, IdempotencyProperties properties, JsonMapper json,
      List<ResponseRetention> retentions, List<ProblemCustomizer> customizers, UnavailableDependencies unavailable,
      ReleaseQueue releases, UnavailableCodes unavailableCodes) {
    this.unavailableCodes = unavailableCodes;
    this.unavailable = unavailable;
    this.releases = releases;
    this.store = store;
    this.properties = properties;
    this.json = json;
    this.retentions = retentions(retentions);
    this.customizers = customizers;
    this.methods = properties.methods().stream().map(m -> m.toUpperCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
    this.replayedHeaders = new java.util.HashSet<>(REPLAYED_HEADERS);
    properties.replayedHeaders().forEach(h -> replayedHeaders.add(h.toLowerCase(Locale.ROOT)));
    this.fingerprintHeaders = normalized(properties.fingerprintHeaders());
    this.keyScopeHeaders = normalized(properties.keyScopeHeaders());
    this.paths = properties.paths().stream().map(PathPatternParser.defaultInstance::parse).toList();
    this.requireKeyPaths = properties.requireKeyPaths().stream().map(PathPatternParser.defaultInstance::parse).toList();
    this.unavailableCodePaths = properties.unavailableCodePaths().stream().map(PathPatternParser.defaultInstance::parse).toList();
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String rawKey = request.getHeader(properties.header());
    PathContainer path = PathContainer.parsePath(request.getRequestURI().substring(request.getContextPath().length()));
    boolean requiredHere = matches(requireKeyPaths, path);
    boolean inScope = paths.isEmpty() || matches(paths, path) || requiredHere;
    if (!methods.contains(request.getMethod().toUpperCase(Locale.ROOT)) || !inScope
        || (rawKey == null || rawKey.isBlank()) && !(properties.requireKey() || requiredHere)) {
      chain.doFilter(request, response);
      return;
    }
    if (rawKey == null || rawKey.isBlank()) {
      problem(response, HttpStatus.BAD_REQUEST, "/problems/idempotency-key-required", "idempotency.key-required", properties.header() + " header is required");
      return;
    }
    if (rawKey.length() > 255) {
      problem(response, HttpStatus.BAD_REQUEST, "/problems/idempotency-key-too-long", "idempotency.key-too-long", properties.header() + " must be at most 255 characters");
      return;
    }
    BufferedRequest buffered;
    try {
      buffered = new BufferedRequest(request, (int) properties.maxBodySize().toBytes());
    } catch (BodyTooLarge tooLarge) {
      problem(response, HttpStatus.PAYLOAD_TOO_LARGE, "/problems/request-too-large", "idempotency.request-too-large", "request body exceeds " + properties.maxBodySize());
      return;
    }
    String principal = request.getUserPrincipal() == null ? "" : request.getUserPrincipal().getName();
    Key key = new Key(TenantContext.effective().value(), scoped(principal, request), rawKey);
    String fingerprint = fingerprint(buffered);
    String token = UUID.randomUUID().toString();
    Retention retention = retentions.stream()
        .filter(candidate -> matches(candidate.paths(), path)).findFirst().orElse(null);
    Claim claim;
    try {
      claim = store.claim(key, fingerprint, properties.lease(), token, retention == null);
    } catch (RuntimeException e) {
      releases.add(key, token);
      Throwable cause = unavailable.cause(e);
      if (cause == null) {
        log.error("event=idempotency_decision outcome=error stage=claim error_type={}", e.getClass().getName());
        throw e;
      }
      log.warn("event=idempotency_decision outcome=unavailable stage=claim error_type={} cause_type={}",
          e.getClass().getName(), cause.getClass().getName());
      response.setHeader(HttpHeaders.RETRY_AFTER, unavailable.retryAfter());
      problem(response, HttpStatus.SERVICE_UNAVAILABLE, "/problems/service-unavailable", unavailableCode(request, path), UnavailableDependencies.DETAIL);
      return;
    }
    switch (claim) {
      case Claim.Won won -> execute(buffered, response, chain, key, won.token(), retention);
      case Claim.Replay replay -> replay(response, replay.response());
      case Claim.InProgress inProgress -> {
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        problem(response, HttpStatus.CONFLICT, "/problems/idempotency-in-progress", "idempotency.in-progress", "a request with this " + properties.header() + " is still being processed");
      }
      case Claim.OutcomeUnknown unknown ->
          problem(response, HttpStatus.CONFLICT, "/problems/idempotency-result-unknown", "idempotency.result-unknown",
              "the original request's outcome is unknown; reconcile it before attempting another execution");
      case Claim.Mismatch mismatch ->
          problem(response, HttpStatus.UNPROCESSABLE_ENTITY, "/problems/idempotency-key-reused", "idempotency.key-reused", "this " + properties.header() + " was used for a different request");
    }
  }

  private void execute(HttpServletRequest request, HttpServletResponse response, FilterChain chain, Key key, String token,
      Retention retention) throws ServletException, IOException {
    RequestOutcome outcome = RequestOutcome.current().orElse(null);
    if (retention == null && outcome != null) {
      outcome.pendingKey(new RequestOutcome.PendingKey(key.tenant(), key.principal(), key.value(), token));
    }
    ContentCachingResponseWrapper wrapper = new ContentCachingResponseWrapper(response);
    chain.doFilter(request, wrapper);
    Map<String, String> headers = new LinkedHashMap<>();
    for (String name : wrapper.getHeaderNames()) {
      if (replayedHeaders.contains(name.toLowerCase(Locale.ROOT)) && wrapper.getHeader(name) != null) {
        headers.put(name, wrapper.getHeader(name));
      }
    }
    if (wrapper.getContentType() != null) {
      headers.put(HttpHeaders.CONTENT_TYPE, wrapper.getContentType());
    }
    StoredResponse stored = new StoredResponse(wrapper.getStatus(), wrapper.getContentAsByteArray(), headers);
    record(key, token, stored, () -> settles(stored, retention, outcome));
    try {
      wrapper.copyBodyToResponse();
    } catch (IOException | RuntimeException e) {
      logWriteFailure("executed", stored.status(), e);
      throw e;
    }
  }

  /** Whether the answer settles the key: true keeps it, false frees the key, null leaves the key as it stands. */
  private static Boolean settles(StoredResponse stored, Retention retention, RequestOutcome outcome) {
    if (retention != null) {
      return retention.rule().retain(stored);
    }
    if (outcome != null && outcome.commitFailed()) {
      return null; // the mark landed with the commit or did not: PENDING until its lease ends, then decided by it
    }
    if (outcome != null && outcome.committed()) {
      return true; // TAKEN
    }
    return stored.status() >= 200 && stored.status() < 300; // a 2xx made a write outside an outermost command
  }

  /**
   * Keeps or releases the handler's answer, or leaves the key as it stands. A failure to keep it is
   * logged and leaves the claim as it was (in-progress, then decided by its state past the lease); the
   * client still gets the handler's answer.
   */
  private void record(Key key, String token, StoredResponse stored, Supplier<Boolean> decision) {
    Boolean retain;
    try {
      retain = decision.get();
    } catch (RuntimeException e) {
      log.error("event=idempotency_record action=retention outcome=error response_status={} error_type={}",
          stored.status(), e.getClass().getName());
      return;
    }
    if (retain == null) {
      log.warn("event=idempotency_record action=leave outcome=commit_unknown response_status={}", stored.status());
      return;
    }
    if (retain) {
      try {
        store.complete(key, token, stored, properties.ttl());
      } catch (RuntimeException e) {
        log.error("event=idempotency_record action=complete outcome=error response_status={} error_type={}",
            stored.status(), e.getClass().getName());
        return;
      }
      log.info("event=idempotency_record action=complete outcome=saved response_status={}", stored.status());
    } else {
      try {
        store.abandon(key, token);
      } catch (RuntimeException e) {
        log.warn("event=idempotency_record action=release outcome=error response_status={} error_type={}",
            stored.status(), e.getClass().getName());
        releases.add(key, token);
      }
    }
  }

  /** The stored status, headers and body, marked as a replay; this request keeps its own request id. */
  private static void replay(HttpServletResponse response, StoredResponse stored) throws IOException {
    log.info("event=idempotency_decision outcome=replay response_status={}", stored.status());
    response.setStatus(stored.status());
    stored.headers().forEach(response::setHeader);
    response.setHeader("Idempotent-Replayed", "true");
    try {
      response.getOutputStream().write(stored.body());
    } catch (IOException | RuntimeException e) {
      logWriteFailure("replay", stored.status(), e);
      throw e;
    }
  }

  /** Written here, before MVC, so the {@link ProblemCustomizer}s are run here too. */
  private void problem(HttpServletResponse response, HttpStatus status, String type, String code, String detail) throws IOException {
    log.info("event=idempotency_decision outcome=rejected code={} response_status={}", code, status.value());
    ProblemDetail body = Problems.stamp(ProblemDetail.forStatusAndDetail(status, detail));
    body.setType(URI.create(type));
    body.setProperty("code", code);
    HttpHeaders headers = new HttpHeaders();
    customizers.forEach(c -> c.customize(body, headers));
    headers.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
    response.setStatus(status.value());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    try {
      try {
        json.writeValue(response.getOutputStream(), body);
      } catch (JacksonIOException wrapped) {
        // Jackson 3 wraps the stream's IOException; the container gets it as it was thrown.
        throw wrapped.getCause() instanceof IOException io ? io : new IOException(wrapped);
      }
    } catch (IOException | RuntimeException e) {
      logWriteFailure("problem", status.value(), e);
      throw e;
    }
  }

  private static void logWriteFailure(String source, int status, Exception failure) {
    log.error("event=idempotency_response_write source={} outcome=error response_status={} error_type={}",
        source, status, failure.getClass().getName());
  }

  private String unavailableCode(HttpServletRequest request, PathContainer path) {
    String code = unavailableCodePaths.isEmpty() || matches(unavailableCodePaths, path) ? properties.unavailableCode() : null;
    if (code == null || code.isBlank()) {
      code = unavailableCodes.of(request);
    }
    return code == null ? "idempotency.unavailable" : code;
  }

  /** Parses each retention's paths; refuses one that names none, and two whose paths overlap. */
  private static List<Retention> retentions(List<ResponseRetention> rules) {
    List<Retention> parsed = new java.util.ArrayList<>();
    for (ResponseRetention rule : rules) {
      List<String> named = rule.paths() == null ? List.of() : rule.paths();
      if (named.isEmpty()) {
        throw new IllegalStateException(rule.getClass().getName()
            + " names no path: a ResponseRetention decides keys only on the paths it names");
      }
      Retention retention = new Retention(rule, named.stream().map(PathPatternParser.defaultInstance::parse).toList());
      for (Retention other : parsed) {
        for (PathPattern mine : retention.paths()) {
          for (PathPattern theirs : other.paths()) {
            if (overlap(mine, theirs)) {
              throw new IllegalStateException("ResponseRetention paths overlap: " + mine.getPatternString()
                  + " (" + rule.getClass().getName() + ") and " + theirs.getPatternString()
                  + " (" + other.rule().getClass().getName() + ")");
            }
          }
        }
      }
      parsed.add(retention);
    }
    return List.copyOf(parsed);
  }

  /** ponytail: two patterns overlap when they are equal or either matches the other read as a path; no full intersection. */
  private static boolean overlap(PathPattern a, PathPattern b) {
    return a.getPatternString().equals(b.getPatternString())
        || a.matches(PathContainer.parsePath(b.getPatternString()))
        || b.matches(PathContainer.parsePath(a.getPatternString()));
  }

  private static boolean matches(List<PathPattern> patterns, PathContainer path) {
    return patterns.stream().anyMatch(pattern -> pattern.matches(path));
  }

  /** Lowercased, deduplicated, sorted: header order and case never matter. */
  private static List<String> normalized(List<String> headers) {
    return headers.stream().map(h -> h.toLowerCase(Locale.ROOT)).distinct().sorted().toList();
  }

  /**
   * SHA-256 over method, path, query, content type, declared headers and body: what "the same
   * request" means. None declared hashes as before.
   */
  private String fingerprint(BufferedRequest request) {
    MessageDigest digest = sha256();
    for (String part : List.of(request.getMethod(), request.getRequestURI(), String.valueOf(request.getQueryString()), String.valueOf(request.getContentType()))) {
      digest.update(part.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) '\n');
    }
    update(digest, fingerprintHeaders, request);
    digest.update(request.body);
    return HexFormat.of().formatHex(digest.digest());
  }

  /**
   * The principal column, narrowed by the declared scope headers: a SHA-256 over the principal and
   * those headers, 64 hex characters whatever the principal's length. None declared, the principal
   * as it is.
   */
  private String scoped(String principal, HttpServletRequest request) {
    if (keyScopeHeaders.isEmpty()) {
      return principal;
    }
    MessageDigest digest = sha256();
    byte[] bytes = principal.getBytes(StandardCharsets.UTF_8);
    digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
    digest.update(bytes);
    update(digest, keyScopeHeaders, request);
    return HexFormat.of().formatHex(digest.digest());
  }

  /** Each header as its name, its value count (0 when absent) and each value length-prefixed, so absent and empty differ. */
  private static void update(MessageDigest digest, List<String> names, HttpServletRequest request) {
    for (String name : names) {
      List<String> values = Collections.list(request.getHeaders(name));
      digest.update((name + '\n' + values.size() + '\n').getBytes(StandardCharsets.UTF_8));
      for (String value : values) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
        digest.update(bytes);
      }
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static final class BodyTooLarge extends IOException {}

  /** Reads the body once, up to a limit, so it can be hashed and then read again by MVC. */
  static final class BufferedRequest extends HttpServletRequestWrapper {
    final byte[] body;

    BufferedRequest(HttpServletRequest request, int maxBytes) throws IOException {
      super(request);
      byte[] read = request.getInputStream().readNBytes(maxBytes + 1);
      if (read.length > maxBytes) {
        throw new BodyTooLarge();
      }
      this.body = read;
    }

    @Override
    public ServletInputStream getInputStream() {
      ByteArrayInputStream in = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException();
        }

        @Override
        public int read() {
          return in.read();
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }
  }
}
