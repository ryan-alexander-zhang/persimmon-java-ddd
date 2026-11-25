package com.persimmon.ddd.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.persimmon.ddd.application.Command;
import com.persimmon.ddd.application.CommandBus;
import com.persimmon.ddd.application.CommandHandler;
import com.persimmon.ddd.application.ConcurrencyConflictException;
import com.persimmon.ddd.application.ManagesOwnTransactions;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One pooled connection: a handler that records in a transaction of its own only gets it if nothing holds it around the handler. */
@SpringBootTest(properties = {
    "spring.datasource.hikari.maximum-pool-size=1",
    "spring.datasource.hikari.connection-timeout=250"})
class ManagesOwnTransactionsTest {
  /** Records before and after a slow outside call, each in its own transaction. */
  record Charge() implements Command<Integer>, ManagesOwnTransactions {}

  /** The same handler without the marker. */
  record HeldCharge() implements Command<Integer> {}

  record Conflicted() implements Command<Void>, ManagesOwnTransactions {}

  record Probe() implements Command<Boolean>, ManagesOwnTransactions {}

  record ProbeInside() implements Command<Boolean> {}

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class App {
    final AtomicInteger conflicts = new AtomicInteger();

    static int recordTwice(PlatformTransactionManager transactions, JdbcTemplate jdbc) {
      TransactionTemplate own = new TransactionTemplate(transactions);
      own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      int before = own.execute(s -> jdbc.queryForObject("SELECT 1", Integer.class));
      int after = own.execute(s -> jdbc.queryForObject("SELECT 1", Integer.class));
      return before + after;
    }

    @Bean
    CommandHandler<Charge, Integer> chargeHandler(PlatformTransactionManager transactions, JdbcTemplate jdbc) {
      return (command, context) -> recordTwice(transactions, jdbc);
    }

    @Bean
    CommandHandler<HeldCharge, Integer> heldChargeHandler(PlatformTransactionManager transactions, JdbcTemplate jdbc) {
      return (command, context) -> recordTwice(transactions, jdbc);
    }

    @Bean
    CommandHandler<Conflicted, Void> conflictedHandler() {
      return (command, context) -> {
        conflicts.incrementAndGet();
        throw new ConcurrencyConflictException("lost the lock", null);
      };
    }

    @Bean
    CommandHandler<Probe, Boolean> probeHandler() {
      return (command, context) -> TransactionSynchronizationManager.isActualTransactionActive();
    }

    @Bean
    CommandHandler<ProbeInside, Boolean> probeInsideHandler(CommandBus bus) {
      return (command, context) -> bus.send(new Probe(), context);
    }
  }

  @Autowired CommandBus commands;
  @Autowired App app;

  @Test
  void aMarkedCommandHoldsNoConnectionWhileItsHandlerRuns() {
    assertEquals(2, commands.send(new Charge()), "both records got the only connection");
    assertThrows(CannotCreateTransactionException.class, () -> commands.send(new HeldCharge()),
        "unmarked, the unit of work holds the only connection and the handler's own transaction waits for it");
  }

  @Test
  void aMarkedCommandRunsOutsideATransactionButJoinsACallersOne() {
    assertFalse(commands.send(new Probe()));
    assertTrue(commands.send(new ProbeInside()), "sent from inside a handler, it joins the caller's transaction");
  }

  @Test
  void aLostOptimisticLockIsNotRetriedByRunningTheHandlerAgain() {
    app.conflicts.set(0);
    assertThrows(ConcurrencyConflictException.class, () -> commands.send(new Conflicted()));
    assertEquals(1, app.conflicts.get());
  }
}
