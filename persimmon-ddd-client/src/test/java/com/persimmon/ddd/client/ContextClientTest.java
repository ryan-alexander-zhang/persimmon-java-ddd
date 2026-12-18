package com.persimmon.ddd.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Problem details are replayed from fixtures persimmon-ddd-web's RecordedProblemsTest recorded from its own answers. */
class ContextClientTest {
  static final JsonMapper JSON = JsonMapper.builder().build();

  static class OrderingRefused extends RefusedException {
    OrderingRefused(Failure failure) {
      super(failure);
    }
  }

  static class OrderingUnavailable extends UnavailableException {
    OrderingUnavailable(Failure failure) {
      super(failure);
    }
  }

  record Order(String id) {}

  HttpServer server;
  final AtomicReference<String> uri = new AtomicReference<>();
  final AtomicReference<Map<String, List<String>>> headers = new AtomicReference<>();

  final List<ContextClient> opened = new java.util.ArrayList<>();

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
    opened.forEach(ContextClient::close);
  }

  /** The client given, its pool closed after the test; one attempt, as these tests read one answer. */
  ContextClient once(ContextClient client) {
    opened.add(client);
    return client.with(CallOptions.none().withMaxAttempts(1));
  }

  /** Answers every request with the status, headers and body given, and keeps what was sent. */
  String serve(int status, Map<String, String> answerHeaders, String body) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      uri.set(exchange.getRequestURI().getRawPath()
          + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery()));
      headers.set(Map.copyOf(exchange.getRequestHeaders()));
      answerHeaders.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
      if (bytes.length > 0) exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
  }

  String replay(String fixture) throws IOException {
    JsonNode recorded;
    try (InputStream in = getClass().getResourceAsStream("/persimmon-ddd-web/" + fixture + ".json")) {
      recorded = JSON.readTree(in);
    }
    Map<String, String> answerHeaders = new java.util.HashMap<>();
    recorded.get("headers").properties().forEach(header -> answerHeaders.put(header.getKey(), header.getValue().asString()));
    return serve(recorded.get("status").asInt(), answerHeaders, JSON.writeValueAsString(recorded.get("body")));
  }

  ContextClient client(String baseUrl) {
    // One attempt: these tests read one answer; ContextClientRetryTest covers the retries.
    return once(new ContextClient(RestClient.builder(), HttpClientSettings.defaults(), baseUrl, "s3cret",
        OrderingRefused::new, OrderingUnavailable::new));
  }

  ContextClientException failureOf(String fixture) throws IOException {
    ContextClient client = client(replay(fixture));
    return catchThrowableOfType(ContextClientException.class,
        () -> client.call("placeOrder", HttpMethod.POST, "/orders").body(Map.of("name", "")).send());
  }

  @Test
  void aValidationFailureIsRefusedWithItsFields() throws IOException {
    ContextClientException refused = failureOf("validation-failed");
    assertThat(refused).isInstanceOf(OrderingRefused.class);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.code()).contains("validation.failed");
    assertThat(refused.detail()).contains("Validation failed");
    assertThat(refused.errors()).containsExactly(new FieldError("name", "NotBlank", "must not be blank"));
    assertThat(refused.getMessage()).isEqualTo("OrderingRefused: placeOrder answered 400 validation.failed");
  }

  @Test
  void aRuleRefusalKeepsTheMembersItAdds() throws IOException {
    ContextClientException refused = failureOf("domain-rule");
    assertThat(refused).isInstanceOf(OrderingRefused.class);
    assertThat(refused.status()).isEqualTo(422);
    assertThat(refused.code()).contains("ordering.order-rejected");
    assertThat(refused.detail()).contains("the order breaks a rule");
    assertThat(refused.errors()).isEmpty();
    assertThat(refused.problem()).containsEntry("field", "country").containsEntry("rules", List.of("BR-36", "BR-39"));
  }

  @Test
  void anUncodedRefusalHasNoCode() throws IOException {
    ContextClientException refused = failureOf("not-found");
    assertThat(refused).isInstanceOf(OrderingRefused.class);
    assertThat(refused.status()).isEqualTo(404);
    assertThat(refused.code()).isEmpty();
    assertThat(refused.getMessage()).isEqualTo("OrderingRefused: placeOrder answered 404");
  }

  @Test
  void aCodedUnavailabilityCarriesItsCodeAndRetryAfter() throws IOException {
    ContextClientException unavailable = failureOf("unavailable-coded");
    assertThat(unavailable).isInstanceOf(OrderingUnavailable.class);
    assertThat(unavailable.status()).isEqualTo(503);
    assertThat(unavailable.code()).contains("payment.store-unavailable");
    assertThat(((UnavailableException) unavailable).retryAfter()).contains(Duration.ofSeconds(3));
  }

  @Test
  void anUncodedUnavailabilityHasNoCode() throws IOException {
    ContextClientException unavailable = failureOf("unavailable-uncoded");
    assertThat(unavailable).isInstanceOf(OrderingUnavailable.class);
    assertThat(unavailable.code()).isEmpty();
    assertThat(((UnavailableException) unavailable).retryAfter()).contains(Duration.ofSeconds(3));
  }

  @Test
  void anInternalErrorIsUnavailable() throws IOException {
    ContextClientException unavailable = failureOf("internal-error");
    assertThat(unavailable).isInstanceOf(OrderingUnavailable.class);
    assertThat(unavailable.status()).isEqualTo(500);
    assertThat(((UnavailableException) unavailable).retryAfter()).isEmpty();
  }

  @Test
  void anAnswerThatIsNoProblemDocumentIsReadAsAnEmptyOne() throws IOException {
    ContextClient client = client(serve(502, Map.of("Content-Type", "text/html"), "<html>bad gateway</html>"));
    var unavailable = catchThrowableOfType(OrderingUnavailable.class,
        () -> client.call("readOrder", HttpMethod.GET, "/orders/1").send());
    assertThat(unavailable.status()).isEqualTo(502);
    assertThat(unavailable.problem()).isEmpty();
    assertThat(unavailable.code()).isEmpty();
  }

  @Test
  void noAnswerIsUnavailableWithStatusZero() throws IOException {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    ContextClient client = client("http://127.0.0.1:" + closed);
    var unavailable = catchThrowableOfType(OrderingUnavailable.class,
        () -> client.call("readOrder", HttpMethod.GET, "/orders/1").send());
    assertThat(unavailable.status()).isZero();
    assertThat(unavailable.getCause()).isNotNull();
    assertThat(unavailable.getMessage()).isEqualTo("OrderingUnavailable: readOrder got no answer");
  }

  @Test
  void aCallSendsTheCredentialTheActingHeadersAndItsQuery() throws IOException {
    ContextClient client = client(serve(200, Map.of("Content-Type", "application/json"), "{\"id\":\"o-1\",\"extra\":1}"));

    Order order = client.call("readOrders", HttpMethod.GET, "/creators/{creator}/orders", "c 1/2")
        .acting("X-Acting-Creator", "c-1")
        .acting("X-Acting-Ops-User", " ")
        .acting("X-Acting-Other", null)
        .query("from", LocalDate.of(2026, 1, 2))
        .query("q", "a&b=c +d")
        .query("after", null)
        .answer(Order.class);

    assertThat(order).isEqualTo(new Order("o-1"));
    assertThat(uri.get()).isEqualTo("/creators/c%201%2F2/orders?from=2026-01-02&q=a%26b%3Dc%20%2Bd");
    assertThat(headers.get()).containsEntry("Authorization", List.of("Bearer s3cret"))
        .containsEntry("X-acting-creator", List.of("c-1"))
        .doesNotContainKeys("X-acting-ops-user", "X-acting-other");
  }

  @Test
  void sendReadsNoBody() throws IOException {
    ContextClient client = client(serve(204, Map.of(), ""));
    client.call("cancelOrder", HttpMethod.DELETE, "/orders/{order}", "o-1").send();
    assertThat(uri.get()).isEqualTo("/orders/o-1");
  }

  /** The builder of a calling service with httpclient5, the factory Boot picks then, which resends on its own. */
  static RestClient.Builder underHttpComponents() {
    return RestClient.builder().requestFactory(ClientHttpRequestFactoryBuilder.httpComponents().build());
  }

  final AtomicInteger received = new AtomicInteger();

  ServerSocket dropping;

  @AfterEach
  void stopDropping() throws IOException {
    if (dropping != null) dropping.close();
  }

  /**
   * Counts every request; answers with the status and Retry-After given, or, when the status is 0, stays up and closes
   * every connection unanswered once its request arrived: the answer is lost; -1 resets the connection instead.
   */
  String count(int status) throws IOException {
    if (status <= 0) {
      dropping = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
      ServerSocket socket = dropping;
      Thread dropper = new Thread(() -> {
        while (!socket.isClosed()) {
          try (var connection = socket.accept()) {
            connection.getInputStream().read(new byte[8192]);
            received.incrementAndGet();
            if (status < 0) connection.setSoLinger(true, 0); // closing resets the connection
          } catch (IOException closed) {
            return;
          }
        }
      });
      dropper.setDaemon(true);
      dropper.start();
      return "http://127.0.0.1:" + socket.getLocalPort() + "/";
    }
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      received.incrementAndGet();
      exchange.getRequestBody().readAllBytes();
      exchange.getResponseHeaders().set("Retry-After", "1");
      exchange.sendResponseHeaders(status, -1);
      exchange.close();
    });
    server.start();
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
  }

  @Test
  void nothingIsResentWhateverFactoryTheCallingServiceHas() throws IOException {
    for (int status : new int[] {503, 429, 0, -1}) {
      for (HttpMethod method : new HttpMethod[] {HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.GET}) {
        received.set(0);
        // One attempt of the core's own, so what is counted is the transport's resends alone.
        ContextClient client = once(new ContextClient(underHttpComponents(), HttpClientSettings.defaults(),
            count(status), "s3cret", OrderingRefused::new, OrderingUnavailable::new));
        var call = client.call("anything", method, "/orders/o-1");
        if (method == HttpMethod.POST || method == HttpMethod.PUT) call.body(Map.of("note", "x"));
        assertThatThrownBy(call::send).isInstanceOf(ContextClientException.class);
        assertThat(received).as("%s answered %d", method, status).hasValue(1);
        if (server != null) server.stop(0);
        if (dropping != null) dropping.close();
      }
    }
  }

  @Test
  void theClientsReadTimeoutHolds() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try {
        Thread.sleep(3000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      exchange.close();
    });
    server.start();
    ContextClient client = once(new ContextClient(underHttpComponents(), HttpClientSettings.defaults(),
        "http://127.0.0.1:" + server.getAddress().getPort(), "s3cret", OrderingRefused::new, OrderingUnavailable::new))
        .with(CallOptions.none().withReadTimeout(Duration.ofMillis(300)).withMaxAttempts(1));
    long started = System.nanoTime();
    assertThatThrownBy(() -> client.call("slow", HttpMethod.GET, "/orders/o-1").send())
        .isInstanceOf(OrderingUnavailable.class);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  void bindReadsTheAddressAndCredentialUnderThePrefix() throws IOException {
    String baseUrl = serve(204, Map.of(), "");
    var environment = new MockEnvironment()
        .withProperty("acme.ordering.client.base-url", baseUrl)
        .withProperty("acme.ordering.client.credential", "bound");
    ContextClient client = ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(), HttpClientSettings.defaults(),
        null, null, ClientDefaults.none(),
        OrderingRefused::new, OrderingUnavailable::new);
    client.call("cancelOrder", HttpMethod.DELETE, "/orders/o-1").send();
    assertThat(headers.get()).containsEntry("Authorization", List.of("Bearer bound"));
  }

  @Test
  void bindRefusesAMissingCredential() {
    var environment = new MockEnvironment().withProperty("acme.ordering.client.base-url", "http://localhost");
    assertThatThrownBy(() -> ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(), HttpClientSettings.defaults(),
        null, null, ClientDefaults.none(),
            OrderingRefused::new, OrderingUnavailable::new))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("acme.ordering.client.credential is required");
  }

  @Configuration
  static class OrderingClientConfiguration {
    @Bean
    ContextClient orderingClient(Environment environment) {
      return ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(), HttpClientSettings.defaults(),
        null, null, ClientDefaults.none(),
          OrderingRefused::new, OrderingUnavailable::new);
    }
  }

  @Test
  void aServiceNamingTheAddressButNoCredentialDoesNotStart() {
    new ApplicationContextRunner()
        .withUserConfiguration(OrderingClientConfiguration.class)
        .withPropertyValues("acme.ordering.client.base-url=http://localhost")
        .run(context -> assertThat(context).hasFailed()
            .getFailure().rootCause().hasMessage("acme.ordering.client.credential is required"));
  }
}
