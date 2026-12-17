package com.persimmon.ddd.idempotency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.persimmon.ddd.application.Command;
import com.persimmon.ddd.application.CommandBus;
import com.persimmon.ddd.application.CommandHandler;
import com.persimmon.ddd.application.ManagesOwnTransactions;
import com.persimmon.ddd.application.RequestOutcome;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-141: a key's outcome commits with the outermost command it keys. The key is TAKEN exactly when the command
 * commits; a key never taken is freed, whatever the answer; a commit that failed after its handler returned leaves
 * the key PENDING, decided by its state once the lease ends; a 503 means nothing committed, and a 5xx after a commit
 * is 500 store.outcome-unknown.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:idem-commit;DB_CLOSE_DELAY=-1",
    "spring.sql.init.schema-locations=classpath:persimmon/db/migration/idempotency/h2/V1__persimmon_idempotency.sql,"
        + "classpath:persimmon/db/migration/idempotency/h2/V2__persimmon_idempotency_claim_token.sql,classpath:credits.sql",
    "persimmon.ddd.idempotency.lease=400ms",
    "persimmon.ddd.web.unavailable.code=credit.store-unavailable"})
@AutoConfigureMockMvc
class IdempotencyCommitTest {
  static final Duration PAST_LEASE = Duration.ofMillis(600);

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate jdbc;
  @Autowired CommandBus commands;
  @Autowired IdempotencyStore store;

  /** How the grant goes: committed, failing in its handler, failing at its commit, or committing then failing. */
  record Grant(String mode) implements Command<Void> {}

  record Relay() implements Command<Void>, ManagesOwnTransactions {}

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @RestController
  static class App {
    @Autowired CommandBus commands;
    @Autowired JdbcTemplate jdbc;

    @Bean
    CommandHandler<Grant, Void> grants(JdbcTemplate jdbc) {
      return (grant, context) -> {
        jdbc.update("INSERT INTO credits (amount) VALUES (10)");
        switch (grant.mode()) {
          case "handler-fails" -> throw new DataAccessResourceFailureException("connection lost in the handler");
          case "commit-fails" -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
              throw new DataAccessResourceFailureException("connection lost at the commit");
            }
          });
          case "acknowledgement-lost" -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              throw new DataAccessResourceFailureException("committed, acknowledgement lost");
            }
          });
          default -> {}
        }
        return null;
      };
    }

    @Bean
    CommandHandler<Relay, Void> relays() {
      return (relay, context) -> null;
    }

    @PostMapping("/credits")
    void grant(@RequestHeader("X-Mode") String mode) {
      commands.send(new Grant(mode.equals("fails-after-commit") ? "ok" : mode));
      if (mode.equals("fails-after-commit")) {
        throw new DataAccessResourceFailureException("connection lost after the command committed");
      }
    }

    @PostMapping("/relays")
    void relay() {
      commands.send(new Relay());
    }

    @PostMapping("/writes")
    void write(@RequestHeader("X-Status") int status, jakarta.servlet.http.HttpServletResponse response) {
      jdbc.update("INSERT INTO credits (amount) VALUES (1)"); // a write outside any command: nothing marks
      response.setStatus(status);
    }
  }

  static MockHttpServletRequestBuilder grant(String key, String mode) {
    var request = post("/credits").header("X-Mode", mode).contentType(MediaType.APPLICATION_JSON).content("{}");
    return key == null ? request : request.header("Idempotency-Key", key);
  }

  int credits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM credits", Integer.class);
  }

  String state(String key) {
    List<String> states = jdbc.queryForList(
        "SELECT state FROM persimmon_idempotency WHERE idempotency_key = ?", String.class, key);
    return states.isEmpty() ? "none" : states.getFirst();
  }

  @Test
  void aCommittedCommandTakesTheKeyAndItsAnswerIsReplayed() throws Exception {
    int before = credits();
    mvc.perform(grant("k-ok", "ok")).andExpect(status().isOk());
    assertEquals("COMPLETE", state("k-ok"));
    mvc.perform(grant("k-ok", "ok")).andExpect(status().isOk()).andExpect(header().string("Idempotent-Replayed", "true"));
    assertEquals(before + 1, credits());
  }

  @Test
  void aHandlerThatFailedCommittedNothingSoItIs503AndTheKeyIsFreed() throws Exception {
    int before = credits();
    mvc.perform(grant("k-rolled-back", "handler-fails"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("credit.store-unavailable"));
    assertEquals("none", state("k-rolled-back"));
    mvc.perform(grant("k-rolled-back", "ok")).andExpect(status().isOk());
    assertEquals(before + 1, credits(), "the repeat ran, once");
  }

  @Test
  void aFailureAfterTheCommandCommittedIs500OutcomeUnknownAndIsReplayed() throws Exception {
    int before = credits();
    mvc.perform(grant("k-after", "fails-after-commit"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"))
        .andExpect(header().doesNotExist("Retry-After"));
    mvc.perform(grant("k-after", "fails-after-commit"))
        .andExpect(status().isInternalServerError())
        .andExpect(header().string("Idempotent-Replayed", "true"));
    assertEquals(before + 1, credits(), "the command committed once and never ran again");
  }

  @Test
  void aFailedCommitIsAnUnknownOutcomeThatLeavesTheKeyPendingUntilItsLeaseEnds() throws Exception {
    int before = credits();
    mvc.perform(grant("k-commit", "commit-fails"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
    assertEquals("PENDING", state("k-commit"));
    mvc.perform(grant("k-commit", "ok"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("idempotency.in-progress"));
    Thread.sleep(PAST_LEASE.toMillis());
    mvc.perform(grant("k-commit", "ok")).andExpect(status().isOk());
    assertEquals(before + 1, credits(), "the commit did not land, so the repeat ran");
  }

  @Test
  void aCommitWhoseAcknowledgementWasLostLeavesATakenKeyWhoseOutcomeIsUnknown() throws Exception {
    int before = credits();
    mvc.perform(grant("k-landed", "acknowledgement-lost"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
    assertEquals("TAKEN", state("k-landed"), "the mark committed with the command");
    Thread.sleep(PAST_LEASE.toMillis());
    mvc.perform(grant("k-landed", "ok"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("idempotency.result-unknown"));
    assertEquals(before + 1, credits(), "the command is never sent again under its key");
  }

  @Test
  void withoutAKeyA503StillMeansNothingCommitted() throws Exception {
    mvc.perform(grant(null, "handler-fails")).andExpect(status().isServiceUnavailable());
    mvc.perform(grant(null, "fails-after-commit"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
    mvc.perform(grant(null, "commit-fails"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("store.outcome-unknown"));
  }

  @Test
  void aWriteOutsideAnyCommandKeepsA2xxAndFreesAnythingElse() throws Exception {
    mvc.perform(post("/writes").header("Idempotency-Key", "k-write-ok").header("X-Status", "201")).andExpect(status().isCreated());
    assertEquals("COMPLETE", state("k-write-ok"));
    mvc.perform(post("/writes").header("Idempotency-Key", "k-write-no").header("X-Status", "409")).andExpect(status().isConflict());
    assertEquals("none", state("k-write-no"));
  }

  @Test
  void aCommandManagingItsOwnTransactionsIsRefusedUnderAKey() throws Exception {
    mvc.perform(post("/relays").header("Idempotency-Key", "k-relay")).andExpect(status().isInternalServerError());
    assertEquals("none", state("k-relay"));
    mvc.perform(post("/relays")).andExpect(status().isOk());
  }

  @Test
  void aCommandStillRunningAfterItsKeyWasTakenOverCommitsNothing() {
    int before = credits();
    var outcome = new RequestOutcome();
    outcome.pendingKey(new RequestOutcome.PendingKey("__root__", "", "k-stale", "not-the-claims-token"));
    store.claim(new IdempotencyStore.Key("__root__", "", "k-stale"), "fingerprint", Duration.ofMinutes(1), "the-claims-token");
    assertThrows(IllegalStateException.class,
        () -> RequestOutcome.runWith(outcome, () -> commands.send(new Grant("ok"))));
    assertEquals(before, credits(), "the unit rolled back");
    assertEquals(false, outcome.committed());
  }

  @Test
  void anExpiredPendingKeyIsFreedAndTheRepeatRuns() throws Exception {
    int before = credits();
    store.claim(new IdempotencyStore.Key("__root__", "", "k-crashed"), fingerprint("/credits", "{}"),
        Duration.ofMillis(1), "a-crashed-request");
    Thread.sleep(20);
    mvc.perform(grant("k-crashed", "ok")).andExpect(status().isOk());
    assertEquals(before + 1, credits());
  }

  static String fingerprint(String path, String body) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    digest.update(("POST\n" + path + "\nnull\napplication/json\n" + body).getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(digest.digest());
  }
}
