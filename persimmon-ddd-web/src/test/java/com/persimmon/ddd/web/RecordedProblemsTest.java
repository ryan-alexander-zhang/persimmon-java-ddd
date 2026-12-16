package com.persimmon.ddd.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.persimmon.ddd.application.EntityNotFoundException;
import com.persimmon.ddd.core.DomainException;
import com.persimmon.ddd.core.ErrorCategory;
import com.persimmon.ddd.core.ErrorCode;
import com.persimmon.ddd.web.payment.PaymentStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The problem details persimmon-ddd-web answers, kept as persimmon-ddd-client's test fixtures: the client, on Spring
 * Boot 4 and Java 17, replays these to prove it reads what this module, on Spring Boot 3.5, actually sends. Fails when
 * an answer differs from its fixture; {@code -Dpersimmon.record=true} writes the fixtures afresh.
 */
@SpringBootTest(properties = {
    "persimmon.ddd.web.unavailable.retry-after=2500ms",
    "persimmon.ddd.web.unavailable.codes.payment=payment.store-unavailable"})
@AutoConfigureMockMvc
class RecordedProblemsTest {
  static final Path FIXTURES = Path.of("../persimmon-ddd-client/src/test/resources/persimmon-ddd-web");
  static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  @Autowired MockMvc mvc;

  enum Code implements ErrorCode {
    ORDER_REJECTED;

    @Override
    public String code() {
      return "ordering.order-rejected";
    }

    @Override
    public ErrorCategory category() {
      return ErrorCategory.DOMAIN_RULE;
    }
  }

  record Order(@NotBlank String name, @Positive int qty) {}

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  @Import(PaymentStore.class)
  static class App {
    @PostMapping("/r/validated")
    void validated(@Valid @RequestBody Order order) {}

    @PostMapping("/r/rule")
    void rule() {
      throw new DomainException(Code.ORDER_REJECTED, "the order breaks a rule")
          .with("field", "country")
          .with("rules", List.of("BR-36", "BR-39"));
    }

    @PostMapping("/r/not-found")
    void notFound() {
      throw new EntityNotFoundException("no such order");
    }

    @PostMapping("/r/store-down")
    void storeDown() {
      throw new DataAccessResourceFailureException("password=secret");
    }

    @PostMapping("/r/bug")
    void bug() {
      throw new IllegalStateException("a bug");
    }
  }

  @ParameterizedTest
  @CsvSource({
    "validation-failed, /r/validated",
    "domain-rule, /r/rule",
    "not-found, /r/not-found",
    "unavailable-coded, /payment/store-down",
    "unavailable-uncoded, /r/store-down",
    "internal-error, /r/bug"
  })
  void answersAsRecorded(String name, String path) throws Exception {
    MockHttpServletResponse response = mvc.perform(post(path)
            .header("X-Request-Id", "req-1")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"\",\"qty\":1}"))
        .andReturn().getResponse();

    ObjectNode answer = JSON.createObjectNode();
    answer.put("status", response.getStatus());
    ObjectNode headers = answer.putObject("headers");
    for (String header : List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.RETRY_AFTER)) {
      if (response.getHeader(header) != null) headers.put(header, response.getHeader(header));
    }
    answer.set("body", JSON.readTree(response.getContentAsString()));

    Path fixture = FIXTURES.resolve(name + ".json");
    if (Boolean.getBoolean("persimmon.record")) {
      Files.createDirectories(FIXTURES);
      JSON.writeValue(fixture.toFile(), answer);
    }
    JsonNode recorded = JSON.readTree(fixture.toFile());
    assertThat(answer).as("%s differs from its fixture; rerun with -Dpersimmon.record=true", fixture).isEqualTo(recorded);
  }
}
