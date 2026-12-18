package com.persimmon.ddd.client;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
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
 * bearer credential. A 2xx is the answer; any other answer is read as a problem document into the context client's
 * {@link RefusedException} or, for a 5xx, its {@link UnavailableException}; no answer at all is unavailable too.
 * Nothing is retried, by the core or under it: whatever request factory the calling service's builder has, a call
 * goes over an Apache HttpClient with a pooled connection manager that the client builds for itself with its own
 * automatic retries turned off (left on, it resends a 429 or 503 after waiting its Retry-After, and any call but a
 * POST whose answer was lost), and with the calling service's {@code spring.http.clients} settings (timeouts,
 * redirects, SSL bundle).
 *
 * <p>A context client wraps one, built in its auto-configuration with {@link #bind}:
 *
 * <pre>{@code
 * @AutoConfiguration(afterName = "org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration")
 * @ConditionalOnProperty("acme.sales-credit.client.base-url")
 * public class SalesCreditClientAutoConfiguration {
 *   @Bean @ConditionalOnMissingBean
 *   SalesCreditClient salesCreditClient(Environment environment, RestClient.Builder builder, HttpClientSettings settings) {
 *     return new SalesCreditClient(ContextClient.bind(environment, "acme.sales-credit.client", builder, settings,
 *         SalesCreditRefusedException::new, SalesCreditUnavailableException::new));
 *   }
 * }
 * }</pre>
 */
public final class ContextClient {
  private static final ParameterizedTypeReference<Map<String, Object>> PROBLEM = new ParameterizedTypeReference<>() {};

  private final RestClient client;
  private final String baseUrl;
  private final String credential;
  private final Function<Failure, ? extends RefusedException> refused;
  private final Function<Failure, ? extends UnavailableException> unavailable;

  /**
   * A client of the address and credential bound under {@code prefix}: {@code <prefix>.base-url} and
   * {@code <prefix>.credential}, in canonical form. Either missing or blank fails, naming the property, so a calling
   * service that names the address but not its credential does not start.
   */
  public static ContextClient bind(
      Environment environment,
      String prefix,
      RestClient.Builder builder,
      HttpClientSettings settings,
      Function<Failure, ? extends RefusedException> refused,
      Function<Failure, ? extends UnavailableException> unavailable) {
    Binder binder = Binder.get(environment);
    return new ContextClient(builder, settings, required(binder, prefix + ".base-url"),
        required(binder, prefix + ".credential"), refused, unavailable);
  }

  /**
   * @param builder the calling service's own builder, cloned, so that its trace continues into the service called; its
   *     request factory is replaced by one that resends nothing
   * @param settings the calling service's HTTP client settings, Boot's {@code HttpClientSettings} bean, or
   *     {@link HttpClientSettings#defaults()}
   * @param baseUrl the service's address; a trailing "/" is dropped
   * @param credential the calling service's own credential, sent as {@code Authorization: Bearer} on every call
   * @param refused the context client's refusal, made from the failure
   * @param unavailable the context client's unavailability, made from the failure
   */
  public ContextClient(
      RestClient.Builder builder,
      HttpClientSettings settings,
      String baseUrl,
      String credential,
      Function<Failure, ? extends RefusedException> refused,
      Function<Failure, ? extends UnavailableException> unavailable) {
    if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("baseUrl is required");
    if (credential == null || credential.isBlank()) throw new IllegalArgumentException("credential is required");
    this.client = builder.clone().requestFactory(ClientHttpRequestFactoryBuilder.httpComponents()
        .withHttpClientCustomizer(HttpClientBuilder::disableAutomaticRetries)
        .build(settings)).build();
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.credential = credential;
    this.refused = refused;
    this.unavailable = unavailable;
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
    // Not HttpHeaders: its API differs between Spring 6 and 7, and the core runs on both.
    private final Map<String, String> acting = new LinkedHashMap<>();
    private final List<String> queryNames = new ArrayList<>();
    private final List<Object> queryValues = new ArrayList<>();
    private Object body;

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

    private <T> T exchange(Reader<T> read) {
      RestClient.RequestBodySpec request =
          client.method(method).uri(uri()).headers(headers -> {
            headers.setBearerAuth(credential);
            acting.forEach(headers::set);
          });
      if (body != null) request.body(body);
      try {
        return request.exchange((sent, received) -> {
          if (received.getStatusCode().is2xxSuccessful()) return read.read(received);
          throw failed(received);
        });
      } catch (ResourceAccessException noAnswer) {
        throw unavailable.apply(new Failure(operation, 0, null, null, List.of(), Map.of(), null, noAnswer));
      }
    }

    private ContextClientException failed(ConvertibleClientHttpResponse received) throws IOException {
      int status = received.getStatusCode().value();
      Map<String, Object> problem = problem(received);
      var failure = new Failure(operation, status, text(problem.get("code")), text(problem.get("detail")),
          errors(problem.get("errors")), problem, retryAfter(received.getHeaders()), null);
      return status >= 500 ? unavailable.apply(failure) : refused.apply(failure);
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

  /** Retry-After in whole seconds, as persimmon-ddd-web sends it; null where absent or an HTTP date. */
  private static Duration retryAfter(HttpHeaders headers) {
    String seconds = headers.getFirst(HttpHeaders.RETRY_AFTER);
    try {
      return seconds == null ? null : Duration.ofSeconds(Long.parseLong(seconds.trim()));
    } catch (NumberFormatException notSeconds) {
      return null;
    }
  }
}
