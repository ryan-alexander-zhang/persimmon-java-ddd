package com.persimmon.ddd.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.http.HttpMethod;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

/** ADR-139's retry rules, deadline and settings, against a server that answers each request as it is scripted. */
class ContextClientRetryTest {
  record Order(String id) {}

  /** How one request is answered: a status with a problem code and Retry-After, dropped unanswered, or after a pause. */
  record Reply(int status, String code, String retryAfter, boolean drop, long pauseMillis) {
    static Reply of(int status) {
      return new Reply(status, null, null, false, 0);
    }

    static Reply coded(int status, String code, String retryAfter) {
      return new Reply(status, code, retryAfter, false, 0);
    }

    static Reply dropped() {
      return new Reply(0, null, null, true, 0);
    }

    static Reply after(long pauseMillis) {
      return new Reply(200, null, null, false, pauseMillis);
    }
  }

  final List<Map<String, String>> requests = Collections.synchronizedList(new ArrayList<>());
  ServerSocket server;
  ContextClient client;

  @AfterEach
  void stop() throws IOException {
    if (client != null) client.close();
    if (server != null) server.close();
  }

  /** A server answering its requests in the order scripted; past the script, every request is answered 200. */
  String serve(Reply... script) throws IOException {
    Deque<Reply> replies = new ArrayDeque<>(List.of(script));
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    ServerSocket socket = server;
    Thread accepting = new Thread(() -> {
      while (!socket.isClosed()) {
        try (Socket connection = socket.accept()) {
          Map<String, String> headers = read(connection);
          requests.add(headers);
          Reply reply = replies.isEmpty() ? Reply.of(200) : replies.poll();
          if (reply.drop()) continue;
          if (reply.pauseMillis() > 0) Thread.sleep(reply.pauseMillis());
          answer(connection.getOutputStream(), reply);
        } catch (IOException | InterruptedException closed) {
          if (socket.isClosed()) return;
        }
      }
    });
    accepting.setDaemon(true);
    accepting.start();
    return "http://127.0.0.1:" + socket.getLocalPort();
  }

  /** The request's headers, lower-cased, its body read past. */
  static Map<String, String> read(Socket connection) throws IOException {
    BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1));
    Map<String, String> headers = new HashMap<>();
    headers.put(":request", in.readLine());
    for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
      int colon = line.indexOf(':');
      headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
    }
    int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
    for (int i = 0; i < length; i++) in.read();
    return headers;
  }

  static void answer(OutputStream out, Reply reply) throws IOException {
    String body = reply.status() == 200 ? "{\"id\":\"o-1\"}"
        : reply.code() == null ? "{\"status\":" + reply.status() + "}"
        : "{\"status\":" + reply.status() + ",\"code\":\"" + reply.code() + "\"}";
    String type = reply.status() == 200 ? "application/json" : "application/problem+json";
    String head = "HTTP/1.1 " + reply.status() + " X\r\nContent-Type: " + type + "\r\nContent-Length: "
        + body.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n"
        + (reply.retryAfter() == null ? "" : "Retry-After: " + reply.retryAfter() + "\r\n") + "\r\n";
    out.write((head + body).getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  ContextClient client(String baseUrl) {
    client = new ContextClient(RestClient.builder(), HttpClientSettings.defaults(), baseUrl, "s3cret",
        RefusedException::new, UnavailableException::new);
    return client.with(CallOptions.none().withInitialBackoff(Duration.ofMillis(10)).withMaxBackoff(Duration.ofMillis(20)));
  }

  ContextClientException failureOf(Runnable call) {
    return catchThrowableOfType(ContextClientException.class, call::run);
  }

  @Test
  void aReadIsRetriedOn503AndWhenItsAnswerIsLost() throws IOException {
    ContextClient orders = client(serve(Reply.of(503), Reply.dropped()));
    assertThat(orders.call("order", HttpMethod.GET, "/orders/o-1").answer(Order.class)).isEqualTo(new Order("o-1"));
    assertThat(requests).hasSize(3);
  }

  @Test
  void a429AndA504AreNeverRetriedAndA429sRetryAfterIsTheCallers() throws IOException {
    ContextClient orders = client(serve(Reply.coded(429, "ordering.too-soon", "7"), Reply.of(504)));
    var tooSoon = failureOf(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send());
    assertThat(tooSoon).isInstanceOf(RefusedException.class);
    assertThat(((RefusedException) tooSoon).retryAfter()).contains(Duration.ofSeconds(7));
    assertThat(tooSoon.attempts()).isEqualTo(1);
    var tooLong = failureOf(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send());
    assertThat(tooLong).isInstanceOf(UnavailableException.class);
    assertThat(requests).hasSize(2);
  }

  @Test
  void aWriteNotMarkedKeyedIsNeverRetried() throws IOException {
    ContextClient orders = client(serve(Reply.of(503), Reply.dropped(), Reply.of(500)));
    var unavailable = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").body(Map.of()).send());
    assertThat(unavailable.outcomeUnknown()).isFalse();
    var lost = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").body(Map.of()).send());
    assertThat(lost.status()).isZero();
    assertThat(lost.outcomeUnknown()).isTrue();
    var failed = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").body(Map.of()).send());
    assertThat(failed.outcomeUnknown()).isTrue();
    assertThat(requests).hasSize(3);
  }

  @Test
  void aKeyedWriteIsRetriedUnderOneKeyWhenLost_On503_AndWhileInProgress() throws IOException {
    ContextClient orders = client(serve(Reply.dropped(), Reply.of(503),
        Reply.coded(409, "idempotency.in-progress", "0"))).with(CallOptions.none().withMaxAttempts(4)
            .withInitialBackoff(Duration.ofMillis(10)).withMaxBackoff(Duration.ofMillis(20)));
    assertThat(orders.call("place", HttpMethod.POST, "/orders").keyed().body(Map.of()).answer(Order.class))
        .isEqualTo(new Order("o-1"));
    assertThat(requests).hasSize(4);
    assertThat(requests).extracting(sent -> sent.get("idempotency-key")).doesNotContainNull().containsOnly(
        requests.get(0).get("idempotency-key"));
  }

  @Test
  void aKeyedWriteIsNotRetriedOn500NorOnAResultUnknownAndItsOutcomeIsUnknown() throws IOException {
    ContextClient orders = client(serve(Reply.of(500), Reply.coded(409, "idempotency.result-unknown", null)));
    var failed = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").keyed().body(Map.of()).send());
    assertThat(failed).isInstanceOf(UnavailableException.class);
    assertThat(failed.outcomeUnknown()).isTrue();
    var unknown = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").keyed().body(Map.of()).send());
    assertThat(unknown).isInstanceOf(UnavailableException.class);
    assertThat(unknown.outcomeUnknown()).isTrue();
    assertThat(requests).hasSize(2);
  }

  @Test
  void anAttemptThatNeverReachedTheServiceIsRetriedForAnyCall() throws IOException {
    int closed;
    try (ServerSocket nobody = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closed = nobody.getLocalPort();
    }
    ContextClient orders = client("http://127.0.0.1:" + closed);
    var refused = failureOf(() -> orders.call("place", HttpMethod.POST, "/orders").body(Map.of()).send());
    assertThat(refused).isInstanceOf(UnavailableException.class);
    assertThat(refused.attempts()).isEqualTo(3);
    assertThat(refused.outcomeUnknown()).isFalse();
    assertThat(refused).hasMessageEndingWith("got no answer after 3 attempts");
  }

  @Test
  void everyWriteSendsAKeyAndNoReadDoes() throws IOException {
    ContextClient orders = client(serve(Reply.of(503)));
    orders.call("price", HttpMethod.POST, "/prices").read().body(Map.of()).send();
    orders.call("order", HttpMethod.GET, "/orders/o-1").send();
    orders.call("place", HttpMethod.PUT, "/orders/o-1").body(Map.of()).send();
    orders.call("place", HttpMethod.PUT, "/orders/o-1").idempotencyKey("mine").body(Map.of()).send();
    assertThat(requests).extracting(sent -> sent.get("idempotency-key"))
        .containsExactly(null, null, null, requests.get(3).get("idempotency-key"), "mine");
    assertThat(requests.get(3).get("idempotency-key")).isNotBlank();
  }

  @Test
  void noRetryStartsWhoseWaitAndReadTheDeadlineNoLongerHolds() throws IOException {
    ContextClient orders = client(serve(Reply.coded(503, "ordering.store-unavailable", "30")));
    long started = System.nanoTime();
    var unavailable = failureOf(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send());
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    assertThat(((UnavailableException) unavailable).retryAfter()).contains(Duration.ofSeconds(30));
    assertThat(requests).hasSize(1);
  }

  @Test
  void anAttemptsReadTimeoutIsCutToWhatRemainsOfTheDeadline() throws IOException {
    ContextClient orders = client(serve(Reply.after(3000)))
        .with(CallOptions.none().withDeadline(Duration.ofMillis(400)).withReadTimeout(Duration.ofSeconds(5)));
    long started = System.nanoTime();
    var lost = failureOf(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send());
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1500));
    assertThat(lost.attempts()).isEqualTo(1);
  }

  @Test
  void noMoreThanMaxAttemptsAreMade() throws IOException {
    ContextClient orders = client(serve(Reply.of(503), Reply.of(503), Reply.of(503)))
        .with(CallOptions.none().withMaxAttempts(2).withMaxBackoff(Duration.ofMillis(20)));
    var unavailable = failureOf(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send());
    assertThat(unavailable.attempts()).isEqualTo(2);
    assertThat(unavailable).hasMessage("UnavailableException: order answered 503 after 2 attempts");
    assertThat(requests).hasSize(2);
  }

  static ContextClient bind(MockEnvironment environment, ClientDefaults defaults, Object meterRegistry) {
    return ContextClient.bind(environment, "acme.ordering.client", RestClient.builder(), HttpClientSettings.defaults(),
        null, meterRegistry, defaults, RefusedException::new, UnavailableException::new);
  }

  @Test
  void eachValueComesFromTheCoreTheSharedPrefixTheContextClientItsPrefixAndTheCall() {
    var environment = new MockEnvironment()
        .withProperty("acme.clients.base-url", "http://shared")
        .withProperty("acme.clients.credential", "shared")
        .withProperty("acme.clients.connect-timeout", "3s")
        .withProperty("acme.clients.read-timeout", "7s")
        .withProperty("acme.ordering.client.deadline", "30s");
    client = bind(environment, ClientDefaults.none().withSharedPrefix("acme.clients")
        .withReadTimeout(Duration.ofSeconds(9)).withDeadline(Duration.ofSeconds(20)), null);
    Settings settings = client.settings();
    assertThat(settings.connectTimeout()).isEqualTo(Duration.ofSeconds(3)); // the shared prefix
    assertThat(settings.readTimeout()).isEqualTo(Duration.ofSeconds(9)); // the context client's
    assertThat(settings.deadline()).isEqualTo(Duration.ofSeconds(30)); // the context's prefix
    assertThat(settings.maxAttempts()).isEqualTo(3); // the core's
    assertThat(client.with(CallOptions.none().withReadTimeout(Duration.ofSeconds(60))).settings().readTimeout())
        .isEqualTo(Duration.ofSeconds(60)); // the call's
  }

  @Test
  void anAddressUnderTheContextsPrefixReplacesTheSharedPairTogether() {
    var environment = new MockEnvironment()
        .withProperty("acme.clients.base-url", "http://shared")
        .withProperty("acme.clients.credential", "shared")
        .withProperty("acme.ordering.client.base-url", "http://ordering");
    assertThatThrownBy(() -> bind(environment, ClientDefaults.none().withSharedPrefix("acme.clients"), null))
        .isInstanceOf(IllegalStateException.class).hasMessage("acme.ordering.client.credential is required");
  }

  @Test
  void aValueOutOfRangeIsRefusedAtStartAndAtWith() {
    var environment = new MockEnvironment()
        .withProperty("acme.ordering.client.base-url", "http://ordering")
        .withProperty("acme.ordering.client.credential", "s3cret");
    assertThatThrownBy(() -> bind(environment, ClientDefaults.none().withMaxAttempts(0), null))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("max-attempts");
    assertThatThrownBy(() -> bind(environment, ClientDefaults.none().withInitialBackoff(Duration.ofSeconds(5)), null))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("initial-backoff");
    assertThatThrownBy(() -> bind(environment.withProperty("acme.ordering.client.ssl-bundle", "private"),
            ClientDefaults.none(), null))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("ssl-bundle");
    client = bind(new MockEnvironment()
        .withProperty("acme.ordering.client.base-url", "http://ordering")
        .withProperty("acme.ordering.client.credential", "s3cret"), ClientDefaults.none(), null);
    assertThatThrownBy(() -> client.with(CallOptions.none().withDeadline(Duration.ZERO)))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("deadline");
  }

  @Test
  void thePoolsUseIsPublishedAndClosingTheClientClosesItsPool() throws IOException {
    var registry = new SimpleMeterRegistry();
    var environment = new MockEnvironment()
        .withProperty("acme.ordering.client.base-url", serve())
        .withProperty("acme.ordering.client.credential", "s3cret")
        .withProperty("acme.ordering.client.max-connections", "7");
    ContextClient orders = bind(environment, ClientDefaults.none(), registry);
    assertThat(registry.get("httpcomponents.httpclient.pool.total.max").tag("httpclient", "acme.ordering.client")
        .gauge().value()).isEqualTo(7);
    orders.with(CallOptions.none()).close(); // a copy closes nothing
    orders.call("order", HttpMethod.GET, "/orders/o-1").send();
    orders.close();
    assertThatThrownBy(() -> orders.call("order", HttpMethod.GET, "/orders/o-1").send())
        .isInstanceOf(IllegalStateException.class).hasMessage("Connection pool shut down");
  }
}
