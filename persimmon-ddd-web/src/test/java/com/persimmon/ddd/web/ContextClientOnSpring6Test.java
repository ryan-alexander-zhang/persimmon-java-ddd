package com.persimmon.ddd.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.persimmon.ddd.client.ContextClient;
import com.persimmon.ddd.client.RefusedException;
import com.persimmon.ddd.client.UnavailableException;
import com.persimmon.ddd.core.DomainException;
import com.persimmon.ddd.web.RecordedProblemsTest.Code;
import com.persimmon.ddd.web.payment.PaymentStore;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/**
 * persimmon-ddd-client, built for Spring Boot 4, run here on this module's Spring 6: a persimmon-ddd application tests
 * its own clients in process, so the core must use only API both Spring lines have.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "persimmon.ddd.web.unavailable.codes.payment=payment.store-unavailable")
class ContextClientOnSpring6Test {
  @LocalServerPort int port;

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  @Import(PaymentStore.class)
  static class App {
    @GetMapping("/s/orders/{order}")
    Map<String, String> read(
        @PathVariable String order,
        @RequestHeader("X-Acting-Creator") String creator,
        @RequestHeader("Authorization") String authorization,
        @RequestParam String from) {
      return Map.of("order", order, "creator", creator, "authorization", authorization, "from", from);
    }

    @PostMapping("/s/rule")
    void rule() {
      throw new DomainException(Code.ORDER_REJECTED, "the order breaks a rule").with("field", "country");
    }
  }

  ContextClient client() {
    return new ContextClient(RestClient.builder(), "http://localhost:" + port + "/", "s3cret",
        RefusedException::new, UnavailableException::new);
  }

  @Test
  void aCallCarriesTheCredentialActingHeadersAndQuery() {
    Map<String, String> answer = client().call("readOrder", HttpMethod.GET, "/s/orders/{order}", "o 1")
        .acting("X-Acting-Creator", "c-1")
        .acting("X-Acting-Ops-User", null)
        .query("from", LocalDate.of(2026, 1, 2))
        .answer(new ParameterizedTypeReference<Map<String, String>>() {});
    assertThat(answer).containsExactlyInAnyOrderEntriesOf(Map.of(
        "order", "o 1", "creator", "c-1", "authorization", "Bearer s3cret", "from", "2026-01-02"));
  }

  @Test
  void aRefusalIsRead() {
    var refused = catchThrowableOfType(RefusedException.class,
        () -> client().call("placeOrder", HttpMethod.POST, "/s/rule").send());
    assertThat(refused.status()).isEqualTo(422);
    assertThat(refused.code()).contains("ordering.order-rejected");
    assertThat(refused.problem()).containsEntry("field", "country");
  }

  @Test
  void anUnavailabilityIsRead() {
    var unavailable = catchThrowableOfType(UnavailableException.class,
        () -> client().call("pay", HttpMethod.POST, "/payment/store-down").send());
    assertThat(unavailable.code()).contains("payment.store-unavailable");
    assertThat(unavailable.retryAfter()).isPresent().get().isInstanceOf(Duration.class);
  }
}
