package com.persimmon.ddd.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code require-key-paths} makes the key mandatory on some paths only; a listed path is in scope even outside {@code paths}. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-require-paths;DB_CLOSE_DELAY=-1",
    "persimmon.ddd.idempotency.paths=/api2/**",
    "persimmon.ddd.idempotency.require-key-paths=/bills/*/charges"})
@AutoConfigureMockMvc
class IdempotencyRequireKeyPathsTest {
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  static class App {
    final AtomicInteger calls = new AtomicInteger();

    @PostMapping({"/api2/messages", "/bills/{bill}/charges"})
    Map<String, Object> call() {
      return Map.of("call", calls.incrementAndGet());
    }
  }

  @Autowired MockMvc mvc;
  @Autowired App app;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM persimmon_idempotency");
    app.calls.set(0);
  }

  @Test
  void aRequiredPathRefusesAMissingOrBlankKey() throws Exception {
    mvc.perform(post("/bills/b-1/charges")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("idempotency.key-required"));
    mvc.perform(post("/bills/b-1/charges").header("Idempotency-Key", " "))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("idempotency.key-required"));
    assertEquals(0, app.calls.get());
  }

  @Test
  void anotherPathInScopeStillTakesNoKey() throws Exception {
    mvc.perform(post("/api2/messages")).andExpect(status().isOk()).andExpect(jsonPath("$.call").value(1));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM persimmon_idempotency", Integer.class));
  }

  @Test
  void aKeyedRequestOnARequiredPathIsClaimedAndReplayedThoughOutsidePaths() throws Exception {
    mvc.perform(post("/bills/b-1/charges").header("Idempotency-Key", "k")).andExpect(jsonPath("$.call").value(1));
    mvc.perform(post("/bills/b-1/charges").header("Idempotency-Key", "k"))
        .andExpect(header().string("Idempotent-Replayed", "true"))
        .andExpect(jsonPath("$.call").value(1));
  }
}
