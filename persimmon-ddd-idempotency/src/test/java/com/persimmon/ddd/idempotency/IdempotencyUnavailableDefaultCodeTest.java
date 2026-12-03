package com.persimmon.ddd.idempotency;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/** By default the claim-time 503 carries the code the handler's own 503 would: the request's context's, else the web module's. */
@SpringBootTest(classes = IdempotencyUnavailableTest.App.class, properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-unavailable-default;DB_CLOSE_DELAY=-1",
    "persimmon.ddd.web.unavailable.code=context.store-unavailable",
    "persimmon.ddd.web.unavailable.codes.payment=payment.store-unavailable"})
@AutoConfigureMockMvc
class IdempotencyUnavailableDefaultCodeTest {
  @Autowired MockMvc mvc;

  @Test
  void theClaimTime503CarriesTheHandlersCode() throws Exception {
    mvc.perform(post("/messages").header("Idempotency-Key", "down"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("context.store-unavailable"));
    mvc.perform(post("/payment/messages").header("Idempotency-Key", "down"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("payment.store-unavailable"));
  }
}
