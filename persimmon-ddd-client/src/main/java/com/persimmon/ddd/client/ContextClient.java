package com.persimmon.ddd.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.net.ssl.SSLHandshakeException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The HTTP half of a context's client: every call goes to one persimmon-ddd-web service with the calling service's
 * bearer credential, and is retried by the rules of ADR-139 within its deadline. A 2xx is the answer; any other
 * answer is read as a problem document into the context client's {@link RefusedException} (any 4xx but 409
 * {@code idempotency.in-progress} and {@code idempotency.result-unknown}) or its {@link UnavailableException}; no
 * answer at all is unavailable too.
 *
 * <p>Calls go over an Apache HttpClient and a pool of the client's own, its automatic retries off, so this is the one
 * layer that retries: the calling service does not wrap a call in another retry. An attempt that never reached the
 * service is retried for any call; a wait for a pooled connection is not. A read (a GET, or a call marked
 * {@link Call#read()}) is retried when sent with no answer and on 408, 500, 502 or 503; a write only when marked
 * {@link Call#keyed()}, its service keeping its outcome under its Idempotency-Key, when sent with no answer and on
 * 502, 503 or 409 {@code idempotency.in-progress}. Nothing else is: not 429, whose Retry-After is the caller's; not
 * 504. Every write sends an Idempotency-Key, the same on each attempt. Before attempt n+1 the client waits the
 * Retry-After sent, or a random time up to the lesser of max-backoff and initial-backoff times 2 to the n-1; it starts
 * no attempt past the deadline, nor one whose full read timeout the deadline no longer holds, and cuts each attempt's
 * timeouts to what remains of it.
 *
 * <p>A context client wraps one, built in its auto-configuration with {@link #bind}, and closes it with its bean:
 *
 * <pre>{@code
 * @AutoConfiguration(afterName = "org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration")
 * @ConditionalOnProperty("acme.sales-credit.client.base-url")
 * public class SalesCreditClientAutoConfiguration {
 *   @Bean @ConditionalOnMissingBean
 *   SalesCreditClient salesCreditClient(Environment environment, RestClient.Builder builder,
 *       HttpClientSettings settings, ObjectProvider<SslBundles> bundles, ObjectProvider<MeterRegistry> registry) {
 *     return new SalesCreditClient(ContextClient.bind(environment, "acme.sales-credit.client", builder, settings,
 *         bundles.getIfAvailable(), registry.getIfAvailable(),
 *         ClientDefaults.none().withReadTimeout(Duration.ofSeconds(75)).withDeadline(Duration.ofSeconds(80)),
 *         SalesCreditRefusedException::new, SalesCreditUnavailableException::new));
 *   }
 * }
 * }</pre>
 */
public final class ContextClient implements AutoCloseable {
  private static final ParameterizedTypeReference<Map<String, Object>> PROBLEM = new ParameterizedTypeReference<>() {};
  private static final String IN_PROGRESS = "idempotency.in-progress";
  private static final String RESULT_UNKNOWN = "idempotency.result-unknown";

  private final RestClient client;
  private final Transport transport;
  private final boolean owner;
  private final Settings settings;
  private final String baseUrl;
  private final String credential;
  private final Function<Failure, ? extends RefusedException> refused;
  private final Function<Failure, ? extends UnavailableException> unavailable;

  /**
   * A client bound under {@code prefix}: {@code <prefix>.base-url} and {@code <prefix>.credential}, in canonical form,
   * or, where the context's prefix names neither, the pair under the shared prefix; and every value ADR-139 names
   * (connect-timeout, read-timeout, deadline, max-attempts, initial-backoff, max-backoff, connection-acquire-timeout,
   * max-connections, idle-timeout, connection-ttl), each from the core's defaults, replaced by the shared prefix, the
   * context client's defaults and the context's prefix in turn. {@code <prefix>.ssl-bundle} names the bundle TLS is
   * built from, else the one {@code spring.http.clients} names. A missing address or credential, or a value out of
   * range, stops the start.
   *
   * @param sslBundles the calling service's bundles; null where it has none, when no ssl-bundle may be named
   * @param meterRegistry the calling service's Micrometer {@code MeterRegistry}, where the pool's use is published
   *     under the prefix's name; null where it has none
   */
  public static ContextClient bind(
      Environment environment,
      String prefix,
      RestClient.Builder builder,
      HttpClientSettings httpClientSettings,
      SslBundles sslBundles,
      Object meterRegistry,
      ClientDefaults defaults,
      Function<Failure, ? extends RefusedException> refused,
      Function<Failure, ? extends UnavailableException> unavailable) {
    Binder binder = Binder.get(environment);
    String addressed = defaults.sharedPrefix() != null
            && !binder.bind(prefix + ".base-url", String.class).isBound()
            && !binder.bind(prefix + ".credential", String.class).isBound()
        ? defaults.sharedPrefix()
        : prefix;
    String bundle = binder.bind(prefix + ".ssl-bundle", String.class).orElse(null);
    if (bundle != null && sslBundles == null) {
      throw new IllegalStateException(prefix + ".ssl-bundle names " + bundle + " but the service has no SSL bundles");
    }
    return new ContextClient(builder, Settings.resolve(binder, prefix, defaults),
        bundle != null ? sslBundles.getBundle(bundle) : httpClientSettings.sslBundle(), prefix, meterRegistry,
        required(binder, addressed + ".base-url"), required(binder, addressed + ".credential"), refused, unavailable);
  }

  /**
   * A client with the core's defaults and no metrics.
   *
   * @param builder the calling service's own builder, cloned, so that its trace continues into the service called; its
   *     request factory is replaced by the client's own
   * @param httpClientSettings the calling service's HTTP client settings, for the SSL bundle they name: Boot's
   *     {@code HttpClientSettings} bean, or {@link HttpClientSettings#defaults()}
   * @param baseUrl the service's address; a trailing "/" is dropped
   * @param credential the calling service's own credential, sent as {@code Authorization: Bearer} on every call
   * @param refused the context client's refusal, made from the failure
   * @param unavailable the context client's unavailability, made from the failure
   */
  public ContextClient(
      RestClient.Builder builder,
      HttpClientSettings httpClientSettings,
      String baseUrl,
      String credential,
      Function<Failure, ? extends RefusedException> refused,
      Function<Failure, ? extends UnavailableException> unavailable) {
    this(builder, Settings.CORE, httpClientSettings.sslBundle(), "persimmon.ddd.client", null, baseUrl, credential,
        refused, unavailable);
  }

  private ContextClient(
      RestClient.Builder builder,
      Settings settings,
      SslBundle bundle,
      String name,
      Object meterRegistry,
      String baseUrl,
      String credential,
      Function<Failure, ? extends RefusedException> refused,
      Function<Failure, ? extends UnavailableException> unavailable) {
    if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("baseUrl is required");
    if (credential == null || credential.isBlank()) throw new IllegalArgumentException("credential is required");
    this.transport = new Transport(name, settings, bundle, meterRegistry);
    this.client = builder.clone().requestFactory(transport.factory).build();
    this.owner = true;
    this.settings = settings;
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.credential = credential;
    this.refused = refused;
    this.unavailable = unavailable;
  }

  private ContextClient(ContextClient original, Settings settings) {
    this.transport = original.transport;
    this.client = original.client;
    this.owner = false;
    this.settings = settings;
    this.baseUrl = original.baseUrl;
    this.credential = original.credential;
    this.refused = original.refused;
    this.unavailable = original.unavailable;
  }

  /**
   * A copy of this client whose calls take these values, over the same pool. A value out of range is refused here.
   * Closing the copy closes nothing.
   */
  public ContextClient with(CallOptions options) {
    return new ContextClient(this, settings.with(options));
  }

  Settings settings() {
    return settings;
  }

  /** Closes the client's pool and its evictor; a copy made by {@link #with} closes nothing. */
  @Override
  public void close() {
    if (owner) transport.close();
  }

  /**
   * One call, made when its answer is asked for.
   *
   * @param operation the name the failure and the exception message carry
   * @param path a URI template under the base URL, such as {@code /creators/{creator}/revenue}
   * @param uriVariables the template's variables in order, encoded as URI variables
   */
  public Call call(String operation, HttpMethod method, String path, Object... uriVariables) {
    return new Call(operation, method, path, uriVariables);
  }

  public final class Call {
    private final String operation;
    private final HttpMethod method;
    private final String path;
    private final Object[] uriVariables;
    private final Map<String, String> acting = new LinkedHashMap<>();
    private final List<String> queryNames = new ArrayList<>();
    private final List<Object> queryValues = new ArrayList<>();
    private Object body;
    private boolean read;
    private boolean keyed;
    private String key;

    private Call(String operation, HttpMethod method, String path, Object[] uriVariables) {
      this.operation = operation;
      this.method = method;
      this.path = path;
      this.uriVariables = uriVariables == null ? new Object[0] : uriVariables;
    }

    /** A header naming who acts. A null or blank value sends nothing. */
    public Call acting(String header, String value) {
      if (value != null && !value.isBlank()) acting.put(header, value);
      return this;
    }

    /** A query parameter, sent as {@code value.toString()} encoded as a URI variable. A null value sends nothing. */
    public Call query(String name, Object value) {
      if (value != null) {
        queryNames.add(name);
        queryValues.add(value.toString());
      }
      return this;
    }

    public Call body(Object body) {
      this.body = body;
      return this;
    }

    /** Marks a call that changes nothing, such as a POST that only reads: retried as a read, sent with no key. */
    public Call read() {
      this.read = true;
      return this;
    }

    /**
     * Marks a write whose service keeps its outcome under its Idempotency-Key (persimmon-ddd-idempotency's paths, ADR-141),
     * so it is retried when sent with no answer and on 502, 503 or 409 {@code idempotency.in-progress}. An unmarked write
     * is never retried.
     */
    public Call keyed() {
      this.keyed = true;
      return this;
    }

    /** This call's own Idempotency-Key, in place of the one the client makes for it. */
    public Call idempotencyKey(String key) {
      this.key = key;
      return this;
    }

    private boolean reads() {
      return read || method == HttpMethod.GET || method == HttpMethod.HEAD || method == HttpMethod.OPTIONS;
    }

    /** The answer read as {@code type}; null where it has no body. */
    public <T> T answer(Class<T> type) {
      return exchange(received -> received.bodyTo(type));
    }

    public <T> T answer(ParameterizedTypeReference<T> type) {
      return exchange(received -> received.bodyTo(type));
    }

    /** The call, its answer's body not read. */
    public void send() {
      exchange(received -> null);
    }

    private URI uri() {
      UriComponentsBuilder uri = UriComponentsBuilder.fromUriString(baseUrl + path);
      Object[] variables = new Object[uriVariables.length + queryValues.size()];
      System.arraycopy(uriVariables, 0, variables, 0, uriVariables.length);
      for (int i = 0; i < queryNames.size(); i++) {
        // A placeholder per value, filled after the path's in order, so a value is encoded as a URI variable is.
        uri.queryParam(queryNames.get(i), "{persimmonQuery" + i + "}");
        variables[uriVariables.length + i] = queryValues.get(i);
      }
      return uri.encode().buildAndExpand(variables).toUri();
    }

    private <T> T exchange(Reader<T> reader) {
      boolean reads = reads();
      String sentKey = reads ? null : key != null ? key : UUID.randomUUID().toString();
      long deadline = System.nanoTime() + settings.deadline().toNanos();
      boolean unknown = false;
      Duration retryAfter = null;
      for (int attempts = 1; ; attempts++) {
        Duration left = Duration.ofNanos(deadline - System.nanoTime());
        Answer<T> answer = Transport.attempt(least(settings.connectTimeout(), left), least(settings.readTimeout(), left),
            least(settings.connectionAcquireTimeout(), left), () -> attempt(reader, sentKey));
        if (answer.succeeded) return answer.value;
        Failure failure = answer.failure;
        String code = failure.code();
        int status = failure.status();
        boolean noAnswer = status == 0 && answer.sent;
        boolean idempotencyPending = status == 409 && (IN_PROGRESS.equals(code) || RESULT_UNKNOWN.equals(code));
        if (!reads) unknown |= noAnswer || status >= 500 && status != 503 || idempotencyPending;
        boolean writeRetried = !reads && keyed;
        boolean retried = status == 0 && !answer.sent && !answer.poolFull
            || noAnswer && (reads || writeRetried)
            || reads && (status == 408 || status == 500 || status == 502 || status == 503)
            || writeRetried && (status == 502 || status == 503 || status == 409 && IN_PROGRESS.equals(code));
        if (failure.retryAfter() != null) retryAfter = failure.retryAfter();
        Duration wait = failure.retryAfter() != null ? failure.retryAfter()
            : backoff(settings.initialBackoff(), settings.maxBackoff(), attempts);
        // Compared as durations, so a Retry-After of any size never overflows.
        boolean fits = wait.plus(settings.readTimeout()).compareTo(Duration.ofNanos(deadline - System.nanoTime())) <= 0;
        if (!retried || attempts >= settings.maxAttempts() || !fits || !sleep(wait)) {
          throw finished(failure, attempts, unknown, idempotencyPending, retryAfter);
        }
      }
    }

    private <T> Answer<T> attempt(Reader<T> reader, String sentKey) {
      RestClient.RequestBodySpec request =
          client.method(method).uri(uri()).headers(headers -> {
            headers.setBearerAuth(credential);
            acting.forEach(headers::set);
            if (sentKey != null) headers.set("Idempotency-Key", sentKey);
          });
      if (body != null) request.body(body);
      try {
        return request.exchange((sent, received) -> received.getStatusCode().is2xxSuccessful()
            ? Answer.of(reader.read(received))
            : Answer.failed(answered(received)));
      } catch (ResourceAccessException noAnswer) {
        Throwable cause = noAnswer.getCause();
        boolean neverSent = neverReached(cause);
        boolean poolFull = cause instanceof ConnectionRequestTimeoutException;
        return Answer.lost(new Failure(operation, 0, null, null, List.of(), Map.of(), null, noAnswer, 1, false),
            !neverSent && !poolFull, poolFull);
      }
    }

    private Failure answered(ConvertibleClientHttpResponse received) throws IOException {
      Map<String, Object> problem = problem(received);
      return new Failure(operation, received.getStatusCode().value(), text(problem.get("code")),
          text(problem.get("detail")), errors(problem.get("errors")), problem, retryAfter(received.getHeaders()), null,
          1, false);
    }

    private ContextClientException finished(
        Failure last, int attempts, boolean unknown, boolean idempotencyPending, Duration retryAfter) {
      Failure failure = new Failure(last.operation(), last.status(), last.code(), last.detail(), last.errors(),
          last.problem(), retryAfter, last.cause(), attempts, unknown);
      boolean refusal = last.status() >= 400 && last.status() < 500 && !idempotencyPending;
      return refusal ? refused.apply(failure) : unavailable.apply(failure);
    }

  }

  /** A random wait between 0 and the lesser of max-backoff and initial-backoff times 2 to the n-1. */
  static Duration backoff(Duration initial, Duration max, int attempts) {
    long cap = Math.min(max.toMillis(), initial.toMillis() << Math.min(attempts - 1, 30));
    return Duration.ofMillis(ThreadLocalRandom.current().nextLong(cap + 1));
  }

  /** One attempt's result: the answer read, or the failure it left, and whether a request was sent at all. */
  private record Answer<T>(boolean succeeded, T value, Failure failure, boolean sent, boolean poolFull) {
    static <T> Answer<T> of(T value) {
      return new Answer<>(true, value, null, true, false);
    }

    static <T> Answer<T> failed(Failure failure) {
      return new Answer<>(false, null, failure, true, false);
    }

    static <T> Answer<T> lost(Failure failure, boolean sent, boolean poolFull) {
      return new Answer<>(false, null, failure, sent, poolFull);
    }
  }

  /** The attempt never reached the service: refused, unknown host, connect timeout, TLS handshake. */
  static boolean neverReached(Throwable cause) {
    for (Throwable t = cause; t != null; t = t.getCause()) {
      if (t instanceof ConnectException || t instanceof ConnectTimeoutException || t instanceof UnknownHostException
          || t instanceof NoRouteToHostException || t instanceof SSLHandshakeException) {
        return true;
      }
    }
    return false;
  }

  private static Duration least(Duration value, Duration left) {
    return value.compareTo(left) < 0 ? value : left;
  }

  /** Waits; false where the thread was interrupted, which ends the call. */
  private static boolean sleep(Duration wait) {
    try {
      Thread.sleep(wait.toMillis());
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private interface Reader<T> {
    T read(ConvertibleClientHttpResponse received) throws IOException;
  }

  private static String required(Binder binder, String name) {
    String value = binder.bind(name, String.class).orElse(null);
    if (value == null || value.isBlank()) throw new IllegalStateException(name + " is required");
    return value;
  }

  /** The problem document; empty where the answer is not one, such as a proxy's HTML page. */
  private static Map<String, Object> problem(ConvertibleClientHttpResponse received) {
    try {
      Map<String, Object> problem = received.bodyTo(PROBLEM);
      return problem == null ? Map.of() : problem;
    } catch (RuntimeException unreadable) {
      return Map.of();
    }
  }

  private static List<FieldError> errors(Object errors) {
    if (!(errors instanceof List<?> listed)) return List.of();
    List<FieldError> read = new ArrayList<>();
    for (Object error : listed) {
      if (error instanceof Map<?, ?> member) {
        read.add(new FieldError(text(member.get("field")), text(member.get("code")), text(member.get("message"))));
      }
    }
    return read;
  }

  private static String text(Object value) {
    return value instanceof String text ? text : null;
  }

  /** Retry-After in whole seconds, as persimmon-ddd-web sends it; null where absent, negative or an HTTP date. */
  private static Duration retryAfter(HttpHeaders headers) {
    String seconds = headers.getFirst(HttpHeaders.RETRY_AFTER);
    try {
      long parsed = seconds == null ? -1 : Long.parseLong(seconds.trim());
      return parsed < 0 ? null : Duration.ofSeconds(parsed);
    } catch (NumberFormatException notSeconds) {
      return null;
    }
  }
}
