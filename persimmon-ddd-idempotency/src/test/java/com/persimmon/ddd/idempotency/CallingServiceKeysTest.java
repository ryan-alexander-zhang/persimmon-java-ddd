package com.persimmon.ddd.idempotency;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.persimmon.ddd.idempotency.ordering.OrderingController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The calling service is the request's principal, so a key is scoped by the service that sent it (ADR-139). */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-callers;DB_CLOSE_DELAY=-1",
    "spring.autoconfigure.exclude=",
    "persimmon.ddd.calling-services.services.legacy-backend.credential=legacy-secret",
    "persimmon.ddd.calling-services.services.legacy-backend.contexts=*",
    "persimmon.ddd.calling-services.services.sender.credential=sender-secret",
    "persimmon.ddd.calling-services.services.sender.contexts=*"})
@AutoConfigureMockMvc
class CallingServiceKeysTest {
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @Import(OrderingController.class)
  static class App {}

  @Autowired MockMvc mvc;

  static MockHttpServletRequestBuilder place(String credential) {
    return post("/orders").header("Authorization", "Bearer " + credential).header("Idempotency-Key", "k-1")
        .contentType(MediaType.APPLICATION_JSON).content("{\"item\":\"a\"}");
  }

  @Test
  void aKeySentByTwoCallingServicesIsTwoClaims() throws Exception {
    mvc.perform(place("legacy-secret")).andExpect(status().isOk()).andExpect(content().string("order-1"));
    mvc.perform(place("sender-secret")).andExpect(status().isOk()).andExpect(content().string("order-2"));
    mvc.perform(place("legacy-secret"))
        .andExpect(status().isOk())
        .andExpect(header().string("Idempotent-Replayed", "true"))
        .andExpect(content().string("order-1"));
  }
}
