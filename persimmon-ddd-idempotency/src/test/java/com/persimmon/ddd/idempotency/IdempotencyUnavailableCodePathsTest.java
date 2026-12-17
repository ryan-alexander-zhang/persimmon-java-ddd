package com.persimmon.ddd.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code unavailable-code} applies on {@code unavailable-code-paths} only; elsewhere a claim the store
 * cannot take answers the code the handler's own 503 would carry.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-unavailable-code-paths;DB_CLOSE_DELAY=-1",
    "persimmon.ddd.web.unavailable.code=billing.store-unavailable",
    "persimmon.ddd.web.unavailable.retry-after=2s",
    "persimmon.ddd.idempotency.paths=/api2/**",
    "persimmon.ddd.idempotency.require-key-paths=/bills/*/charges",
    "persimmon.ddd.idempotency.unavailable-code=idempotency.unavailable",
    "persimmon.ddd.idempotency.unavailable-code-paths=/api2/**"})
@AutoConfigureMockMvc
class IdempotencyUnavailableCodePathsTest {
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  static class App {
    final AtomicInteger calls = new AtomicInteger();

    @PostMapping({"/api2/messages", "/bills/{bill}/charges"})
    Map<String, Object> call() {
      return Map.of("call", calls.incrementAndGet());
    }

    @Bean
    IdempotencyStore store() {
      return new IdempotencyStore() {
        @Override
        public Claim claim(Key key, String fingerprint, Duration lease, String token, boolean retakeExpiredPending) {
          throw new CannotGetJdbcConnectionException("down", new SQLTransientConnectionException("Connection is not available"));
        }

        @Override
        public void complete(Key key, String token, StoredResponse response, Duration ttl) {}

        @Override
        public void markTaken(Key key, String token) {}

        @Override
        public void abandon(Key key, String token) {}

        @Override
        public int deleteExpired(int limit) {
          return 0;
        }
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired App app;

  @Test
  void aStoreOutageOutsideTheListedPathsAnswersTheHandlersOwnCode() throws Exception {
    mvc.perform(post("/bills/b-1/charges").header("Idempotency-Key", "k"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "2"))
        .andExpect(jsonPath("$.code").value("billing.store-unavailable"));
    assertEquals(0, app.calls.get());
  }

  @Test
  void aStoreOutageOnAListedPathAnswersTheConfiguredCode() throws Exception {
    mvc.perform(post("/api2/messages").header("Idempotency-Key", "k"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "2"))
        .andExpect(jsonPath("$.code").value("idempotency.unavailable"));
    assertEquals(0, app.calls.get());
  }
}
