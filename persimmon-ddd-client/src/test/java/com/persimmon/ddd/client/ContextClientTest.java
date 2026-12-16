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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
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

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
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
    return new ContextClient(RestClient.builder(), baseUrl, "s3cret", OrderingRefused::new, OrderingUnavailable::new);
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

  @Test
  void bindReadsTheAddressAndCredentialUnderThePrefix() throws IOException {
    String baseUrl = serve(204, Map.of(), "");
    var environment = new MockEnvironment()
        .withProperty("acme.ordering.client.base-url", baseUrl)
        .withProperty("acme.ordering.client.credential", "bound");
    ContextClient client = ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(),
        OrderingRefused::new, OrderingUnavailable::new);
    client.call("cancelOrder", HttpMethod.DELETE, "/orders/o-1").send();
    assertThat(headers.get()).containsEntry("Authorization", List.of("Bearer bound"));
  }

  @Test
  void bindRefusesAMissingCredential() {
    var environment = new MockEnvironment().withProperty("acme.ordering.client.base-url", "http://localhost");
    assertThatThrownBy(() -> ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(),
            OrderingRefused::new, OrderingUnavailable::new))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("acme.ordering.client.credential is required");
  }

  @Configuration
  static class OrderingClientConfiguration {
    @Bean
    ContextClient orderingClient(Environment environment) {
      return ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(),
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
