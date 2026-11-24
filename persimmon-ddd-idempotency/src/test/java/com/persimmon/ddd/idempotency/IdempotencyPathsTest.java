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

/** {@code paths} confines the filter: a route outside them ignores the key and is never claimed or replayed. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-paths;DB_CLOSE_DELAY=-1",
    "persimmon.ddd.idempotency.paths=/integration/**",
    "persimmon.ddd.idempotency.require-key=true"})
@AutoConfigureMockMvc
class IdempotencyPathsTest {
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  static class App {
    final AtomicInteger calls = new AtomicInteger();

    @PostMapping({"/integration/messages", "/payments"})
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
  void aListedPathIsClaimedAndReplayed() throws Exception {
    mvc.perform(post("/integration/messages")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("idempotency.key-required"));
    mvc.perform(post("/integration/messages").header("Idempotency-Key", "k")).andExpect(jsonPath("$.call").value(1));
    mvc.perform(post("/integration/messages").header("Idempotency-Key", "k"))
        .andExpect(header().string("Idempotent-Replayed", "true"))
        .andExpect(jsonPath("$.call").value(1));
  }

  @Test
  void anotherPathIgnoresTheKeyAndNeedsNone() throws Exception {
    mvc.perform(post("/payments")).andExpect(status().isOk()).andExpect(jsonPath("$.call").value(1));
    mvc.perform(post("/payments").header("Idempotency-Key", "k")).andExpect(jsonPath("$.call").value(2));
    mvc.perform(post("/payments").header("Idempotency-Key", "k"))
        .andExpect(header().doesNotExist("Idempotent-Replayed"))
        .andExpect(jsonPath("$.call").value(3));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM persimmon_idempotency", Integer.class));
  }
}
