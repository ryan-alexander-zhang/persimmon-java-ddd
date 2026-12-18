package com.persimmon.ddd.web;

import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.persimmon.ddd.application.ConcurrencyConflictException;
import com.persimmon.ddd.application.Cursor;
import com.persimmon.ddd.application.EntityNotFoundException;
import com.persimmon.ddd.application.Slice;
import com.persimmon.ddd.core.DomainException;
import com.persimmon.ddd.core.ErrorCategory;
import com.persimmon.ddd.core.ErrorCode;
import com.persimmon.ddd.core.IllegalStateTransitionException;
import com.persimmon.ddd.web.payment.PaymentStore;
import jakarta.validation.ConstraintViolationException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(properties = {
    "persimmon.ddd.web.unavailable.code=test.store-unavailable",
    "persimmon.ddd.web.unavailable.retry-after=2500ms",
    "persimmon.ddd.web.unavailable.codes.payment=payment.store-unavailable",
    "persimmon.ddd.web.too-long.codes.payment=payment.read-too-long"})
@AutoConfigureMockMvc
class WebLayerTest {
  @Autowired MockMvc mvc;

  enum Code implements ErrorCode {
    CREDIT_EXCEEDED("ordering.credit-exceeded"),
    ORDER_REJECTED("ordering.order-rejected"),
    UPSTREAM_DOWN("ordering.upstream-down");

    private final String code;

    Code(String code) {
      this.code = code;
    }

    @Override
    public String code() {
      return code;
    }

    @Override
    public ErrorCategory category() {
      return this == UPSTREAM_DOWN ? ErrorCategory.UNAVAILABLE : ErrorCategory.DOMAIN_RULE;
    }
  }

  record Body(@NotBlank String name) {}

  record Line(int qty) {}

  record Amount(long cents, List<Line> lines) {}

  record Violation(String rule, String detail) {}

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  @Import(PaymentStore.class)
  static class App {
    @Bean
    ProblemCatalog catalog() {
      return () ->
          Map.of(
              Code.CREDIT_EXCEEDED,
              new ProblemDescriptor("/problems/insufficient-credit", 402, "Insufficient credit"));
    }

    @Bean
    ProblemCustomizer source() {
      return (problem, headers) -> {
        problem.setProperty("source", "app");
        headers.set("X-Source", "app");
      };
    }

    @PostMapping("/t/coded")
    void coded() {
      throw new DomainException(Code.CREDIT_EXCEEDED, "over limit");
    }

    @PostMapping("/t/family")
    void family() {
      throw new DomainException(Code.ORDER_REJECTED, "rejected");
    }

    @PostMapping("/t/properties")
    void properties() {
      throw new DomainException(Code.ORDER_REJECTED, "rejected")
          .with("field", "country")
          .with("rules", List.of("BR-36", "BR-39"))
          .with("candidatesLeft", 0)
          .with("invariants", List.of(new Violation("BR-36", "no proxy left")))
          .with("code", "spoofed")
          .with("status", 200);
    }

    @PostMapping("/t/not-found-properties")
    void notFoundProperties() {
      throw new EntityNotFoundException("no such proxy").with("proxy", "p-1000007");
    }

    /** Its getter fails, so Spring cannot write the 200 body (HttpMessageNotWritableException, Spring's own 500). */
    record Unwritable(String name) {
      public String getBroken() {
        throw new IllegalStateException("cannot be written");
      }
    }

    @PostMapping("/t/unwritable")
    Unwritable unwritable(@RequestParam boolean committed) {
      if (committed) {
        com.persimmon.ddd.application.RequestOutcome.current().orElseThrow().markCommitted();
      }
      return new Unwritable("x");
    }

    @PostMapping("/t/read-cut")
    void readCut() {
      throw new org.springframework.dao.QueryTimeoutException("cut");
    }

    @PostMapping("/t/outcome-unknown")
    void outcomeUnknown(@RequestParam boolean wrapped) {
      var unknown = new com.persimmon.ddd.application.OutcomeUnknownException("the SMS went out, the save did not",
          new DataAccessResourceFailureException("connection lost"));
      if (wrapped) {
        throw new IllegalStateException("handler failed", unknown);
      }
      throw unknown;
    }

    @PostMapping("/t/store-down")
    void storeDown() {
      throw new IllegalStateException("mapper failed", new DataAccessResourceFailureException("password=secret"));
    }

    @PostMapping("/t/no-transaction")
    void noTransaction() {
      throw new CannotCreateTransactionException("Could not open JDBC Connection", new SQLException("password=secret"));
    }

    @PostMapping("/t/jdbc-down")
    void jdbcDown() {
      throw new RuntimeException(new SQLTransientConnectionException("pool timeout"));
    }

    @PostMapping("/t/rollback-failed")
    void rollbackFailed() {
      throw new TransactionSystemException("JDBC rollback failed", new SQLException("An I/O error occurred", "08006"));
    }

    @PostMapping("/t/rollback-after-lost-connection")
    void rollbackAfterLostConnection() {
      TransactionSystemException failed = new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed"));
      failed.initApplicationException(new DataAccessResourceFailureException("Failed to obtain JDBC Connection",
          new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out")));
      throw failed;
    }

    @PostMapping("/t/rollback-only-failed")
    void rollbackOnlyFailed() {
      throw new TransactionSystemException("JDBC rollback failed", new SQLException("Connection is closed"));
    }

    @PostMapping("/t/server-shutdown")
    void serverShutdown() {
      throw new IllegalStateException(new SQLException("terminating connection due to administrator command", "57P01"));
    }

    @PostMapping("/t/bad-sql")
    void badSql() {
      throw new IllegalStateException(new SQLException("syntax error", "42601"));
    }

    @PostMapping("/t/upstream-down")
    void upstreamDown() {
      throw new DomainException(Code.UPSTREAM_DOWN, "payment provider down");
    }

    @PostMapping("/t/not-found")
    void notFound() {
      throw new EntityNotFoundException("no such order");
    }

    @PostMapping("/t/conflict")
    void conflict() {
      throw new ConcurrencyConflictException("someone else first", null);
    }

    @PostMapping("/t/transition")
    void transition() {
      throw new IllegalStateTransitionException(null, "PENDING", "SHIPPED");
    }

    @PostMapping("/t/valid")
    void valid(@Valid @RequestBody Body body) {}

    @PostMapping("/t/amount")
    void amount(@RequestBody Amount amount) {}

    @GetMapping("/t/typed")
    void typed(@RequestParam int n) {}

    @GetMapping("/t/param")
    void param(@RequestParam @NotBlank String q) {}

    @GetMapping("/t/violation")
    void violation() {
      throw new ConstraintViolationException("bad", Set.of());
    }

    @GetMapping("/t/boom")
    void boom() {
      throw new IllegalStateException("secret internals");
    }

    @GetMapping("/t/slice")
    Slice<String> slice() {
      return new Slice<>(List.of("a"), new Cursor("next-1"));
    }
  }

  @Test
  void aStatementCutByItsTimeoutIs504WithTheContextsCodeWhereTheContextListsOne() throws Exception {
    for (String path : new String[] {"/payment/read-cut", "/payment/read-cancelled"}) {
      mvc.perform(post(path))
          .andExpect(status().isGatewayTimeout())
          .andExpect(header().doesNotExist("Retry-After"))
          .andExpect(jsonPath("$.type").value("/problems/too-long"))
          .andExpect(jsonPath("$.code").value("payment.read-too-long"));
    }
    for (String path : new String[] {"/payment/socket-timeout", "/payment/pool-full"}) {
      mvc.perform(post(path))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.code").value("payment.store-unavailable"));
    }
    mvc.perform(post("/t/read-cut")) // a context that lists no code keeps the 503
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("test.store-unavailable"));
    mvc.perform(post("/payment/read-cut").param("committed", "true"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
  }

  @Test
  void springsOwn500AfterACommitIsAnOutcomeUnknownAndBeforeOneStaysAsSpringAnswersIt() throws Exception {
    mvc.perform(post("/t/unwritable").param("committed", "true"))
        .andExpect(status().isInternalServerError())
        .andExpect(header().doesNotExist("Retry-After"))
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
    mvc.perform(post("/t/unwritable").param("committed", "false"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").doesNotExist());
  }

  @Test
  void anOutcomeUnknownIs500WhateverItWrapsNever503() throws Exception {
    for (String wrapped : new String[] {"false", "true"}) {
      mvc.perform(post("/t/outcome-unknown").param("wrapped", wrapped))
          .andExpect(status().isInternalServerError())
          .andExpect(header().doesNotExist("Retry-After"))
          .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
    }
  }

  @Test
  void codedExceptionWithCatalogOverrideUsesIt() throws Exception {
    mvc.perform(post("/t/coded"))
        .andExpect(status().is(402))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.type").value("/problems/insufficient-credit"))
        .andExpect(jsonPath("$.title").value("Insufficient credit"))
        .andExpect(jsonPath("$.detail").value("over limit"))
        .andExpect(jsonPath("$.code").value("ordering.credit-exceeded"))
        .andExpect(jsonPath("$.requestId").value(notNullValue()))
        .andExpect(header().exists("X-Request-Id"));
  }

  @Test
  void codedExceptionWithoutOverrideUsesTheCategoryDefault() throws Exception {
    mvc.perform(post("/t/family"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.type").value("/problems/domain-rule-violation"))
        .andExpect(jsonPath("$.code").value("ordering.order-rejected"));
  }

  @Test
  void exceptionPropertiesBecomeProblemMembersButNeverReplaceTheFrameworksOwn() throws Exception {
    mvc.perform(post("/t/properties"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.field").value("country"))
        .andExpect(jsonPath("$.rules[1]").value("BR-39"))
        .andExpect(jsonPath("$.candidatesLeft").value(0))
        .andExpect(jsonPath("$.invariants[0].rule").value("BR-36"))
        .andExpect(jsonPath("$.invariants[0].detail").value("no proxy left"))
        .andExpect(jsonPath("$.code").value("ordering.order-rejected"))
        .andExpect(jsonPath("$.status").value(422));
    mvc.perform(post("/t/not-found-properties"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.proxy").value("p-1000007"));
  }

  @Test
  void anUnavailableStoreAnswers503WithTheConfiguredCodeAndRetryAfter() throws Exception {
    for (String path : List.of("/t/store-down", "/t/no-transaction", "/t/jdbc-down", "/t/rollback-failed", "/t/server-shutdown", "/t/rollback-after-lost-connection")) {
      mvc.perform(post(path))
          .andExpect(status().isServiceUnavailable())
          .andExpect(header().string("Retry-After", "3"))
          .andExpect(header().string("X-Source", "app"))
          .andExpect(jsonPath("$.type").value("/problems/service-unavailable"))
          .andExpect(jsonPath("$.code").value("test.store-unavailable"))
          .andExpect(jsonPath("$.detail").value("A dependency this service needs is unavailable; retry later."))
          .andExpect(jsonPath("$.source").value("app"))
          .andExpect(jsonPath("$.requestId").value(notNullValue()));
    }
  }

  @Test
  void anSqlExceptionWithAnotherSqlStateIsStill500() throws Exception {
    mvc.perform(post("/t/bad-sql")).andExpect(status().isInternalServerError()).andExpect(header().doesNotExist("Retry-After"));
    mvc.perform(post("/t/rollback-only-failed")).andExpect(status().isInternalServerError());
  }

  @Test
  void aDomainExceptionOfCategoryUnavailableAnswers503WithRetryAfter() throws Exception {
    mvc.perform(post("/t/upstream-down"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "3"))
        .andExpect(jsonPath("$.code").value("ordering.upstream-down"));
  }

  @Test
  void uncodedExceptionsMapByTheirFallbackCategory() throws Exception {
    mvc.perform(post("/t/not-found"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").doesNotExist());
    mvc.perform(post("/t/conflict")).andExpect(status().isConflict());
    mvc.perform(post("/t/transition")).andExpect(status().isConflict());
  }

  @Test
  void validationFailuresListFieldErrors() throws Exception {
    mvc.perform(post("/t/valid").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detail").value("Validation failed"))
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.errors[0].field").value("name"))
        .andExpect(jsonPath("$.errors[0].code").value("NotBlank"))
        .andExpect(jsonPath("$.requestId").value(notNullValue()));
    mvc.perform(get("/t/param").param("q", " "))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.errors[0].field").value("q"));
    mvc.perform(get("/t/violation"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.detail").value("Validation failed"));
  }

  @Test
  void unreadableOrMistypedInputIsTheSameCodedAnswerNamingTheField() throws Exception {
    mvc.perform(post("/t/amount").contentType(MediaType.APPLICATION_JSON).content("{\"cents\":5607.1}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.errors[0].field").value("cents"))
        .andExpect(jsonPath("$.errors[0].code").value("typeMismatch"))
        .andExpect(jsonPath("$.requestId").value(notNullValue()))
        .andExpect(header().string("X-Source", "app"));
    mvc.perform(post("/t/amount").contentType(MediaType.APPLICATION_JSON).content("{\"cents\":1,\"lines\":[{\"qty\":\"x\"}]}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errors[0].field").value("lines[0].qty"));
    mvc.perform(post("/t/amount").contentType(MediaType.APPLICATION_JSON).content("{"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.detail").value("Unreadable request body"))
        .andExpect(jsonPath("$.errors").doesNotExist());
    mvc.perform(get("/t/typed").param("n", "abc"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.errors[0].field").value("n"))
        .andExpect(jsonPath("$.errors[0].code").value("typeMismatch"));
    mvc.perform(get("/t/typed"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("validation.failed"))
        .andExpect(jsonPath("$.errors[0].field").value("n"))
        .andExpect(jsonPath("$.errors[0].code").value("required"));
  }

  @Test
  void aContextNamedUnderCodesGetsItsOwnUnavailableCode() throws Exception {
    mvc.perform(post("/payment/store-down"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "3"))
        .andExpect(jsonPath("$.code").value("payment.store-unavailable"));
  }

  @Test
  void springMvcExceptionsKeepTheirStatusAndGetARequestId() throws Exception {
    mvc.perform(get("/t/nowhere"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.requestId").value(notNullValue()));
    mvc.perform(get("/t/coded")).andExpect(status().isMethodNotAllowed());
    mvc.perform(post("/t/valid").contentType(MediaType.APPLICATION_JSON).content("{"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void unexpectedExceptionIs500WithoutInternals() throws Exception {
    mvc.perform(get("/t/boom"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.detail").doesNotExist())
        .andExpect(jsonPath("$.requestId").value(notNullValue()));
  }

  @Test
  void requestIdIsEchoedWhenGiven() throws Exception {
    mvc.perform(post("/t/family").header("X-Request-Id", "req-42"))
        .andExpect(header().string("X-Request-Id", "req-42"))
        .andExpect(jsonPath("$.requestId").value("req-42"));
  }

  @Test
  void aProblemCustomizerShapesEveryProblemSpringMvcWrites() throws Exception {
    mvc.perform(post("/t/coded"))
        .andExpect(header().string("X-Source", "app"))
        .andExpect(jsonPath("$.source").value("app"))
        .andExpect(jsonPath("$.code").value("ordering.credit-exceeded"));
    mvc.perform(get("/t/nowhere")).andExpect(header().string("X-Source", "app")).andExpect(jsonPath("$.source").value("app"));
    mvc.perform(get("/t/boom")).andExpect(header().string("X-Source", "app")).andExpect(jsonPath("$.source").value("app"));
    mvc.perform(get("/t/violation")).andExpect(header().string("X-Source", "app")).andExpect(jsonPath("$.source").value("app"));
    mvc.perform(get("/t/slice")).andExpect(header().doesNotExist("X-Source"));
  }

  @Test
  void cursorIsAPlainString() throws Exception {
    mvc.perform(get("/t/slice"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0]").value("a"))
        .andExpect(jsonPath("$.nextCursor").value("next-1"));
  }
}
