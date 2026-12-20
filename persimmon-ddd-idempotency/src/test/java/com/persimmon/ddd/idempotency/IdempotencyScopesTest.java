package com.persimmon.ddd.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * A {@code scopes} entry gives its paths key-scope and fingerprint headers of their own; every other
 * path keeps the global lists, hashed as before, so an entry never moves another route's keys.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-scopes;DB_CLOSE_DELAY=-1",
    "persimmon.ddd.idempotency.paths=/relay/**",
    "persimmon.ddd.idempotency.key-scope-headers=X-Caller,X-Acting-User",
    "persimmon.ddd.idempotency.scopes[0].paths=/notices/**",
    "persimmon.ddd.idempotency.scopes[0].key-scope-headers=X-Acting-Creator",
    "persimmon.ddd.idempotency.scopes[0].fingerprint-headers=X-Channel"})
@AutoConfigureMockMvc
class IdempotencyScopesTest {
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  static class App {
    final AtomicInteger sent = new AtomicInteger();

    @PostMapping({"/relay/messages", "/notices"})
    Map<String, Object> send(@RequestBody Map<String, Object> body) {
      return Map.of("sent", sent.incrementAndGet());
    }
  }

  @Autowired MockMvc mvc;
  @Autowired App app;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM persimmon_idempotency");
    app.sent.set(0);
  }

  private static MockHttpServletRequestBuilder send(String path, String key, Map<String, String> headers) {
    var request = post(path).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{}");
    headers.forEach(request::header);
    return request;
  }

  @Test
  void aPathOutsideEveryEntryKeepsTheGlobalScopeExactlyAsBefore() throws Exception {
    mvc.perform(send("/relay/messages", "k", Map.of("X-Caller", "bot", "X-Acting-Creator", "c-1"))).andExpect(status().isOk());
    // The scope of the global lists, absent X-Acting-User included; X-Acting-Creator, the entry's, plays no part.
    String expected = IdempotencyScopes.of("", List.of("X-Caller", "X-Acting-User"), Map.of("X-Caller", List.of("bot")));
    assertEquals(expected, jdbc.queryForObject("SELECT principal FROM persimmon_idempotency", String.class));
    mvc.perform(send("/relay/messages", "k", Map.of("X-Caller", "bot", "X-Acting-Creator", "c-2")))
        .andExpect(header().string("Idempotent-Replayed", "true"));
    assertEquals(1, app.sent.get());
  }

  @Test
  void anEntrysPathsAreScopedAndComparedByItsOwnHeaders() throws Exception {
    mvc.perform(send("/notices", "k", Map.of("X-Acting-Creator", "c-1", "X-Channel", "sms"))).andExpect(jsonPath("$.sent").value(1));
    assertEquals(IdempotencyScopes.of("", List.of("x-acting-creator"), Map.of("X-ACTING-CREATOR", List.of("c-1"))),
        jdbc.queryForObject("SELECT principal FROM persimmon_idempotency", String.class));
    // Another acting creator is another key; the global X-Caller is not part of this route's scope.
    mvc.perform(send("/notices", "k", Map.of("X-Acting-Creator", "c-2", "X-Channel", "sms"))).andExpect(jsonPath("$.sent").value(2));
    mvc.perform(send("/notices", "k", Map.of("X-Acting-Creator", "c-1", "X-Channel", "sms", "X-Caller", "other")))
        .andExpect(header().string("Idempotent-Replayed", "true"));
    // The entry's fingerprint header is part of the same request here.
    mvc.perform(send("/notices", "k", Map.of("X-Acting-Creator", "c-1", "X-Channel", "email")))
        .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("idempotency.key-reused"));
    assertEquals(2, app.sent.get());
  }

  @Test
  void theScopeIsTheOneEveryStoredKeyWasClaimedUnder() {
    // Computed by persimmon-ddd-idempotency 0.2.1's filter for the same request: a change here moves every stored key.
    assertEquals("5dfca386c5d9bcca0c8853f867bb69876f3a841a01dd24e47e52a8e3555ca999",
        IdempotencyScopes.of("legacy-backend", List.of("X-Gateway-Creator", "X-Acting-Ops-User", "x-gateway-caller"),
            Map.of("X-Gateway-Caller", List.of("mass-send"), "X-Gateway-Creator", List.of("480"))));
  }

  @Test
  void noScopeHeaderLeavesThePrincipalAsItIs() {
    assertEquals("svc", IdempotencyScopes.of("svc", List.of(), Map.of("X-Caller", List.of("bot"))));
  }

  @Test
  void anEntryWithNoPathsIsRefusedAtStartup() {
    var properties = new IdempotencyProperties(true, "Idempotency-Key", Duration.ofHours(24), Duration.ofMinutes(1), false,
        List.of("POST"), DataSize.ofKilobytes(1), List.of(), List.of(), List.of(), -90, List.of(), List.of(), List.of(),
        "idempotency.unavailable", List.of(new IdempotencyProperties.Scope(List.of(), List.of("X-A"), List.of())));
    IllegalStateException refused = assertThrows(IllegalStateException.class,
        () -> new IdempotencyFilter(null, properties, JsonMapper.builder().build(), List.of(), List.of()));
    assertEquals("persimmon.ddd.idempotency.scopes: an entry names no paths", refused.getMessage());
  }
}
