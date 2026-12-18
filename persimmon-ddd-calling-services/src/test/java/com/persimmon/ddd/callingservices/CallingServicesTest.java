package com.persimmon.ddd.callingservices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.persimmon.ddd.web.HandlerContexts;
import com.persimmon.ddd.web.Problems;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import com.persimmon.ddd.callingservices.billing.BillingController;
import com.persimmon.ddd.callingservices.gateway.GatewayController;
import com.persimmon.ddd.callingservices.notification.NotificationController;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Against a running server, so the error dispatch and actuator's own handler mapping are the real ones. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.application.name=deployable",
      "persimmon.ddd.calling-services.services.legacy-backend.credential=legacy-secret",
      "persimmon.ddd.calling-services.services.legacy-backend.contexts=*",
      "persimmon.ddd.calling-services.services.sender.credential=sender-secret",
      "persimmon.ddd.calling-services.services.sender.contexts=notification",
      "persimmon.ddd.calling-services.services.dormant.credential=",
      "persimmon.ddd.calling-services.services.dormant.contexts=*",
      "persimmon.ddd.calling-services.unguarded-contexts=gateway",
      "persimmon.ddd.calling-services.exempt-paths=/billing-webhook/**,/actuator/health/**",
      "persimmon.ddd.calling-services.acting-headers=X-Acting-Creator,X-Acting-Ops-User",
      "management.endpoints.web.exposure.include=health,info",
      "management.endpoint.health.probes.enabled=true"
    })
class CallingServicesTest {
  static final JsonMapper JSON = new JsonMapper();
  static final HttpClient HTTP = HttpClient.newHttpClient();

  @LocalServerPort int port;

  /** Its own handlers belong to no context: the deployable's. */
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  @Import({BillingController.class, NotificationController.class, GatewayController.class})
  static class App {
    @GetMapping("/deployable/status")
    String status() {
      return "up";
    }
  }

  HttpResponse<String> call(String method, String path, String... headers) throws IOException, InterruptedException {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
        .method(method, HttpRequest.BodyPublishers.noBody());
    if (headers.length > 0) request.headers(headers);
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> get(String path, String... headers) throws IOException, InterruptedException {
    return call("GET", path, headers);
  }

  static String code(HttpResponse<String> response) throws IOException {
    JsonNode body = JSON.readTree(response.body());
    return body.path("code").asText(null);
  }

  @Test
  void theCallingServiceIsTheRequestsPrincipal() throws IOException, InterruptedException {
    var response = get("/creators/c-1/principal", "Authorization", "Bearer legacy-secret");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("legacy-backend");
  }

  @Test
  void aCallWithNoCredentialIsUnauthenticated() throws Exception {
    var response = get("/creators/c-1/invoices");
    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(code(response)).isEqualTo("calling-service.unauthenticated");
    assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
    assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
    assertThat(JSON.readTree(response.body()).path("status").asInt()).isEqualTo(401);
  }

  @Test
  void aCredentialOfNoServiceIsUnauthenticated() throws Exception {
    assertThat(code(get("/creators/c-1/invoices", "Authorization", "Bearer guessed"))).isEqualTo("calling-service.unauthenticated");
    assertThat(code(get("/creators/c-1/invoices", "Authorization", "Basic bGVnYWN5LXNlY3JldA=="))).isEqualTo("calling-service.unauthenticated");
  }

  @Test
  void aBlankCredentialMatchesNoService() throws Exception {
    assertThat(get("/creators/c-1/invoices", "Authorization", "Bearer ").statusCode()).isEqualTo(401);
    assertThat(get("/creators/c-1/invoices", "Authorization", "Bearer  ").statusCode()).isEqualTo(401);
  }

  @Test
  void aServiceAdmittedToEveryContextCallsAny() throws Exception {
    var response = get("/creators/c-1/invoices", "Authorization", "Bearer legacy-secret");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("legacy-backend");
    assertThat(get("/deployable/status", "Authorization", "bearer legacy-secret").statusCode()).isEqualTo(200);
  }

  @Test
  void theContextIsTheHandlersNotThePaths() throws Exception {
    var notices = get("/creators/c-1/notices", "Authorization", "Bearer sender-secret");
    assertThat(notices.statusCode()).isEqualTo(200);
    var invoices = get("/creators/c-1/invoices", "Authorization", "Bearer sender-secret");
    assertThat(invoices.statusCode()).isEqualTo(403);
    assertThat(code(invoices)).isEqualTo("calling-service.not-permitted");
  }

  @Test
  void theActingHeadersListedReachTheHandlerAsGiven() throws Exception {
    var response = get("/creators/c-1/notices", "Authorization", "Bearer sender-secret",
        "X-Acting-Creator", "c-1", "X-Acting-Ops-User", " ", "X-Other", "o");
    assertThat(response.body()).isEqualTo("sender creator=c-1 ops=- other=-");
  }

  @Test
  void codeWithTheRequestReadsTheBoundService() throws Exception {
    assertThat(get("/creators/c-1/sender", "Authorization", "Bearer sender-secret").body()).isEqualTo("sender");
    var unbound = get("/gateway/caller-from-request", "Authorization", "Bearer sender-secret");
    assertThat(unbound.statusCode()).isEqualTo(401);
    assertThat(code(unbound)).isEqualTo("calling-service.unauthenticated");
  }

  @Test
  void anUnguardedContextTakesAnyCallButBindsNoService() throws Exception {
    assertThat(get("/gateway/proxies").statusCode()).isEqualTo(200);
    var caller = get("/gateway/caller", "Authorization", "Bearer legacy-secret");
    assertThat(caller.statusCode()).isEqualTo(401);
    assertThat(code(caller)).isEqualTo("calling-service.unauthenticated");
  }

  @Test
  void theDeployablesOwnHandlersAreGuarded() throws Exception {
    assertThat(get("/deployable/status").statusCode()).isEqualTo(401);
  }

  @Test
  void anExemptPathSkipsTheFilterButNotAsAVariant() throws Exception {
    assertThat(call("POST", "/billing-webhook").statusCode()).isEqualTo(200);
    assertThat(call("POST", "/billing-webhook;x=1").statusCode()).isEqualTo(401);
  }

  @Test
  void aCallNoHandlerMapsIsAnsweredAsBefore() throws Exception {
    assertThat(get("/nowhere").statusCode()).isEqualTo(404);
  }

  @Test
  void anErrorRenderedForACallIsNotTurnedIntoA401() throws Exception {
    assertThat(get("/creators/c-1/teapot", "Authorization", "Bearer sender-secret").statusCode()).isEqualTo(418);
    assertThat(call("POST", "/billing-webhook/forged").statusCode()).isEqualTo(418);
  }

  @Test
  void actuatorIsGuardedExceptItsExemptHealthProbes() throws Exception {
    assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
    assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(200);
    var info = get("/actuator/info");
    assertThat(info.statusCode()).isEqualTo(401);
    assertThat(code(info)).isEqualTo("calling-service.unauthenticated");
    assertThat(get("/actuator/info", "Authorization", "Bearer legacy-secret").statusCode()).isEqualTo(200);
    assertThat(get("/actuator/info", "Authorization", "Bearer sender-secret").statusCode()).isEqualTo(403);
  }

  @Test
  void twoServicesSharingOneCredentialDoNotStart() {
    var properties = new CallingServicesProperties(
        Map.of("a", new CallingServicesProperties.Service("same", List.of("*")),
            "b", new CallingServicesProperties.Service("same", List.of("billing"))),
        List.of(), List.of(), List.of(), -100);
    assertThatThrownBy(() -> new CallingServicesFilter(properties, new HandlerContexts(null, List::of),
            new Problems(List.of()), JSON, List.of()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("share one credential");
  }
}
