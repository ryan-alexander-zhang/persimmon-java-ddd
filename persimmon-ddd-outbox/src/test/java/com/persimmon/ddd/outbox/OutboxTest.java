package com.persimmon.ddd.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.persimmon.ddd.application.Command;
import com.persimmon.ddd.application.CommandBus;
import com.persimmon.ddd.application.CommandContext;
import com.persimmon.ddd.application.CommandHandler;
import com.persimmon.ddd.application.CommandScheduler;
import com.persimmon.ddd.application.CommandType;
import com.persimmon.ddd.application.ContextNames;
import com.persimmon.ddd.application.EventEnvelope;
import com.persimmon.ddd.application.EventType;
import com.persimmon.ddd.application.IntegrationEvent;
import com.persimmon.ddd.application.IntegrationEvents;
import com.persimmon.ddd.application.ManagesOwnTransactions;
import com.persimmon.ddd.application.TenantContext;
import com.persimmon.ddd.application.TenantId;
import com.persimmon.ddd.outbox.billing.BillingAudit;
import com.persimmon.ddd.outbox.billing.BillingListener;
import com.persimmon.ddd.outbox.inventory.InventoryListener;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
public class OutboxTest {
  @EventType(context = "ordering", name = "OrderPlaced", version = 1)
  public record OrderPlaced(String orderId, int lines) implements IntegrationEvent {
    @Override
    public String subject() {
      return orderId;
    }
  }

  @EventType(context = "ordering", name = "OrderShipped", version = 1)
  record OrderShipped(String orderId) implements IntegrationEvent {}

  @CommandType("ordering.CancelOrder")
  record CancelOrder(String orderId) implements Command<Void> {}

  record RenamedLater(String orderId) implements Command<Void> {}

  @CommandType("payment.LookUpCharge")
  record LookUpCharge(String chargeId) implements Command<Void>, ManagesOwnTransactions {}

  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class App implements CommandHandler<CancelOrder, Void> {
    final List<EventEnvelope<OrderPlaced>> received = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The listener waits on this gate for an event of this subject. */
    volatile String gatedSubject;
    volatile java.util.concurrent.CountDownLatch gate;
    /** Counted down when the listener reaches the gate. */
    final java.util.concurrent.Semaphore atGate = new java.util.concurrent.Semaphore(0);
    final List<TenantId> tenants = new ArrayList<>();
    final List<CommandContext> cancelled = new ArrayList<>();
    /** Per look-up: whether a transaction or a bound connection surrounded its handler. */
    final List<Boolean> lookUpsHeldSomething = new ArrayList<>();
    RuntimeException failWith;
    RuntimeException lookUpFailsWith;
    Error cancelFailsWith;

    @Bean
    CommandHandler<LookUpCharge, Void> lookUpHandler(TransactionTemplate own, IntegrationEvents events) {
      return (command, context) -> {
        lookUpsHeldSomething.add(TransactionSynchronizationManager.isActualTransactionActive()
            || !TransactionSynchronizationManager.getResourceMap().isEmpty());
        if (lookUpFailsWith != null) {
          throw lookUpFailsWith;
        }
        own.executeWithoutResult(s -> events.publish(new OrderShipped(command.chargeId()), context));
        return null;
      };
    }

    @Override
    public Void handle(CancelOrder command, CommandContext context) {
      if (cancelFailsWith != null) {
        throw cancelFailsWith;
      }
      cancelled.add(context);
      tenants.add(TenantContext.effective());
      return null;
    }

    @Bean
    BillingListener billing() {
      return new BillingListener();
    }

    @Bean
    BillingAudit billingAudit() {
      return new BillingAudit();
    }

    /** {@code @SpringBootTest} switches metrics off; the outbox gauges and counters need a registry. */
    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }

    @Bean
    InventoryListener inventory() {
      return new InventoryListener();
    }

    @EventListener
    void on(EventEnvelope<OrderPlaced> envelope) {
      if (failWith != null) {
        throw failWith;
      }
      if (envelope.subject().equals(gatedSubject)) {
        atGate.release();
        try {
          gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      received.add(envelope);
      tenants.add(TenantContext.effective());
    }
  }

  @Autowired App app;
  @Autowired BillingListener billing;
  @Autowired BillingAudit billingAudit;
  @Autowired InventoryListener inventory;
  @Autowired IntegrationEvents events;
  @Autowired CommandScheduler scheduler;
  @Autowired OutboxRelay relay;
  @Autowired OutboxStore store;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcTemplate jdbc;
  @Autowired MeterRegistry meters;
  @Autowired OutboxEndpoint endpoint;
  @Autowired OutboxDispatcher dispatcher;
  @Autowired OutboxProperties properties;
  @Autowired OutboxMetrics outboxMetrics;
  @Autowired ApplicationContext application;
  @Autowired ContextNames contexts;
  @Autowired CommandBus commands;

  @BeforeEach
  void clean() {
    for (String table : List.of("persimmon_outbox", "persimmon_dead_letter", "persimmon_inbox")) {
      jdbc.update("DELETE FROM " + table);
    }
    app.received.clear();
    app.tenants.clear();
    app.cancelled.clear();
    app.lookUpsHeldSomething.clear();
    app.lookUpFailsWith = null;
    app.cancelFailsWith = null;
    billing.invoiced.clear();
    billingAudit.failWith = null;
    inventory.reserved.clear();
    inventory.failWith = null;
    inventory.conflictsLeft = 0;
    app.failWith = null;
    app.gatedSubject = null;
    app.atGate.drainPermits();
  }

  private void publish(IntegrationEvent event) {
    tx.executeWithoutResult(s -> events.publish(event, CommandContext.root("cmd-1")));
  }

  private Map<String, Object> row(String table, String orderBy) {
    return jdbc.queryForMap("SELECT * FROM " + table + " ORDER BY " + orderBy + " LIMIT 1");
  }

  private int count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }

  @Test
  void aPublishedEventIsWrittenWithTheCommandAndDeliveredByTheRelay() {
    publish(new OrderPlaced("o-1", 2));
    Map<String, Object> written = row("persimmon_outbox", "id");
    assertEquals("ordering.OrderPlaced", written.get("TYPE"));
    assertEquals("ordering", written.get("SOURCE"), "the source is the event's context, not the application");
    assertEquals("cmd-1", written.get("CORRELATION_ID"));
    assertEquals("cmd-1", written.get("CAUSATION_ID"));
    assertEquals(false, written.get("SENT"));

    assertEquals(1, relay.relay());
    EventEnvelope<OrderPlaced> envelope = app.received.get(0);
    assertEquals(new OrderPlaced("o-1", 2), envelope.payload());
    assertEquals("o-1", envelope.subject());
    assertEquals(true, row("persimmon_outbox", "id").get("SENT"));
    assertEquals(0, relay.relay(), "nothing left to relay");
  }

  @Test
  void theRowCarriesTheWritersTenantAndTheListenerRunsUnderIt() {
    TenantContext.runAs(TenantId.of("acme"), () -> publish(new OrderPlaced("o-1", 1)));
    assertEquals("acme", row("persimmon_outbox", "id").get("TENANT_ID"));
    relay.relay();
    assertEquals(List.of(TenantId.of("acme")), app.tenants);
    assertEquals("acme", app.received.get(0).tenantId());
  }

  @Test
  void aScheduledCommandIsSentWhenDueAsAChildOfTheSchedulingContext() {
    Instant now = Instant.now();
    TenantContext.runAs(
        TenantId.of("acme"),
        () -> tx.executeWithoutResult(s -> {
          scheduler.schedule(new CancelOrder("o-1"), now.plus(Duration.ofHours(1)), CommandContext.root("cmd-1"));
          scheduler.schedule(new CancelOrder("o-2"), now.minusSeconds(1), CommandContext.root("cmd-2"));
        }));
    assertEquals(2, count("persimmon_outbox"));

    assertEquals(1, relay.relay(), "only the due command is claimed");
    assertEquals(1, app.cancelled.size());
    assertEquals("cmd-2", app.cancelled.get(0).correlationId());
    assertEquals(List.of(TenantId.of("acme")), app.tenants);
    assertEquals(0, relay.relay(), "the other waits for its hour");
    Map<String, Object> waiting = row("persimmon_outbox", "id");
    assertEquals(ScheduledCommandWriter.SOURCE, waiting.get("SOURCE"));
    assertEquals("ordering.CancelOrder", waiting.get("TYPE"), "@CommandType names the row, not the class");
  }

  @Test
  void aScheduledCommandThatManagesItsOwnTransactionsRunsOutsideOneAndIsRecordedAfterItReturns() {
    tx.executeWithoutResult(s -> scheduler.schedule(new LookUpCharge("ch-1"), Instant.now().minusSeconds(1), CommandContext.root("c")));
    app.lookUpFailsWith = new IllegalStateException("provider timed out");
    relay.relay();
    assertEquals(List.of(false), app.lookUpsHeldSomething, "no transaction and no connection around the handler");
    assertEquals(0, count("persimmon_inbox"), "a failed run is not recorded, so the retry runs it");

    app.lookUpFailsWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    assertEquals(List.of(false, false), app.lookUpsHeldSomething);
    assertEquals(1, count("persimmon_inbox"));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM persimmon_outbox WHERE type = 'ordering.OrderShipped'", Integer.class),
        "an integration event published in the handler's own transaction is written");

    jdbc.update("UPDATE persimmon_outbox SET sent = FALSE, sent_at = NULL");
    relay.relay();
    assertEquals(2, app.lookUpsHeldSomething.size(), "a redelivered row the inbox recorded is skipped");
  }

  @Test
  void aScheduledCommandWhoseClassIsGoneIsDeadLetteredButARenamedOneStillArrives() {
    tx.executeWithoutResult(s -> {
      scheduler.schedule(new CancelOrder("o-1"), Instant.now().minusSeconds(60), CommandContext.root("c"));
      scheduler.schedule(new CancelOrder("o-2"), Instant.now().minusSeconds(60), CommandContext.root("c"));
    });
    jdbc.update("UPDATE persimmon_outbox SET type = 'com.example.Gone' WHERE payload LIKE '%o-1%'");
    jdbc.update("UPDATE persimmon_outbox SET type = ? WHERE payload LIKE '%o-2%'", CancelOrder.class.getName());
    relay.relay();
    assertEquals(1, app.cancelled.size(), "a row written under the old class name before @CommandType still resolves");
    assertEquals(0, count("persimmon_dead_letter"), "another version may have the class");

    java.time.Clock wall = java.time.Clock.systemUTC();
    assertEquals(1, relayOn(java.time.Clock.offset(wall, properties.unknownTypeWait()), wall).relay());
    assertEquals("PERMANENT", row("persimmon_dead_letter", "id").get("REASON"), "none took it in time");
  }

  /** An instance of the version before {@code OrderPlaced} and {@code CancelOrder} existed, as one still runs while the next is rolled out. */
  private OutboxRelay previousVersion(java.time.Clock clock) {
    return new OutboxRelay(
        store,
        new InProcessOutboxDispatcher(
            application, new JsonMapper(), (type, version) -> Optional.empty(), store, tx, clock, contexts,
            new Upcasters(List.of()), commands, type -> Optional.empty()),
        FailureClassifier.DEFAULT,
        new RetryBackoff(properties.retry().baseBackoff(), properties.retry().maxBackoff()),
        clock, properties, TraceContextCarrier.NOOP, outboxMetrics);
  }

  @Test
  void whatThePreviousVersionHasNoClassForIsLeftToAnInstanceOfTheNext() {
    publish(new OrderPlaced("o-1", 1));
    tx.executeWithoutResult(s -> scheduler.schedule(new CancelOrder("o-2"), Instant.now().minusSeconds(1), CommandContext.root("c")));
    assertEquals(2, previousVersion(java.time.Clock.systemUTC()).relay(), "the old instance claims both first");
    assertEquals(0, count("persimmon_dead_letter"));
    assertEquals(0, jdbc.queryForObject("SELECT MAX(attempts) FROM persimmon_outbox", Integer.class), "no attempt of the new one's is used up");

    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    assertEquals(2, relay.relay());
    assertEquals(List.of(new OrderPlaced("o-1", 1)), app.received.stream().map(EventEnvelope::payload).toList());
    assertEquals(1, app.cancelled.size());
  }

  @Test
  void aRowOfAnUnknownTypeGoesBackForLongerEachTimeAndIsDeadLetteredOnceItHasWaitedLongEnough() {
    publish(new OrderPlaced("o-1", 1));
    MovableClock clock = new MovableClock(Instant.now().plusSeconds(10));
    OutboxRelay old = previousVersion(clock);
    assertEquals(1, old.relay());
    clock.advance(Duration.ofSeconds(9));
    assertEquals(0, old.relay(), "ten seconds after it was written it goes back for ten more");
    clock.advance(Duration.ofSeconds(2));
    assertEquals(1, old.relay());

    clock.advance(Duration.ofMinutes(10));
    assertEquals(1, old.relay());
    clock.advance(Duration.ofSeconds(59));
    assertEquals(0, old.relay());
    clock.advance(Duration.ofSeconds(2));
    assertEquals(1, old.relay(), "but never for longer than max-backoff");
    assertEquals(0, count("persimmon_dead_letter"));

    clock.advance(Duration.ofMinutes(5));
    assertEquals(1, old.relay());
    assertEquals("PERMANENT", row("persimmon_dead_letter", "id").get("REASON"));
    assertEquals(0, count("persimmon_outbox"));
  }

  @Test
  void publishingOutsideATransactionIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> events.publish(new OrderPlaced("o-1", 1), CommandContext.root("c")));
  }

  @Test
  void aTransientFailureIsRetriedWithBackoffThenDeadLettered() {
    publish(new OrderPlaced("o-1", 1));
    app.failWith = new IllegalStateException("broker down");
    relay.relay();
    Map<String, Object> after = row("persimmon_outbox", "id");
    assertEquals(1, after.get("ATTEMPTS"));
    assertNotNull(after.get("NEXT_ATTEMPT_AT"));
    assertEquals(0, relay.relay(), "not due again yet");

    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    assertEquals(0, count("persimmon_outbox"));
    Map<String, Object> dead = row("persimmon_dead_letter", "id");
    assertEquals("RETRIES_EXHAUSTED", dead.get("REASON"));
    assertEquals(3, dead.get("ATTEMPTS"));
    assertTrue(dead.get("LAST_ERROR").toString().contains("broker down"));
  }

  @Test
  void anErrorIsAFailedAttemptToo() {
    tx.executeWithoutResult(s -> scheduler.schedule(new CancelOrder("o-1"), Instant.now().minusSeconds(5), CommandContext.root("c"), "o-1"));
    publish(new OrderPlaced("o-1", 1));
    app.cancelFailsWith = new NoClassDefFoundError("com/example/Missing");
    for (int attempt = 1; attempt <= 3; attempt++) {
      assertEquals(1, relay.relay(), "the command alone; the event waits behind it");
      jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    }
    Map<String, Object> dead = row("persimmon_dead_letter", "id");
    assertEquals("RETRIES_EXHAUSTED", dead.get("REASON"));
    assertEquals(3, dead.get("ATTEMPTS"));
    assertTrue(dead.get("LAST_ERROR").toString().contains("com/example/Missing"));

    relay.relay();
    assertEquals(1, app.received.size(), "its subject moves on");
  }

  @Test
  void anErrorInOneContextNeverKeepsTheEventFromTheContextsAfterIt() {
    publish(new OrderPlaced("o-1", 1));
    billingAudit.failWith = new StackOverflowError();
    relay.relay();
    assertEquals(List.of("o-1"), inventory.reserved);
    assertEquals(1, app.received.size());
    assertEquals(1, row("persimmon_outbox", "id").get("ATTEMPTS"));

    billingAudit.failWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    assertEquals(List.of("o-1"), billing.invoiced, "the retry runs billing alone");
    assertEquals(List.of("o-1"), inventory.reserved);
  }

  @Test
  void theRelayReportsToMicrometerAndTheEndpointListsReplaysAndDiscardsDeadLetters() {
    double deadLetteredBefore = counter("persimmon.outbox.dead_lettered");
    long dispatchedBefore = dispatches();
    publish(new OrderPlaced("o-1", 1));
    publish(new OrderPlaced("o-2", 1));
    assertEquals(2.0, meters.get("persimmon.outbox.pending").gauge().value());
    assertTrue(meters.get("persimmon.outbox.lag.seconds").gauge().value() >= 0.0);

    app.failWith = new PermanentDispatchException("gone");
    relay.relay();
    assertEquals(0.0, meters.get("persimmon.outbox.pending").gauge().value());
    assertEquals(2.0, meters.get("persimmon.outbox.dead_letters").gauge().value());
    assertEquals(deadLetteredBefore + 2, counter("persimmon.outbox.dead_lettered"));
    assertEquals(dispatchedBefore, dispatches());

    @SuppressWarnings("unchecked")
    List<OutboxStore.DeadLetter> letters = (List<OutboxStore.DeadLetter>) endpoint.deadLetters().get("letters");
    assertEquals(2, letters.size());
    assertEquals("ordering.OrderPlaced", letters.get(0).type());
    String first = letters.get(0).eventId();
    String second = letters.get(1).eventId();
    assertEquals(Map.of("eventId", first, "replayed", true), endpoint.replay(first));
    assertEquals(Map.of("eventId", first, "replayed", false), endpoint.replay(first));
    assertEquals(Map.of("eventId", second, "discarded", true), endpoint.discard(second));
    assertEquals(0, count("persimmon_dead_letter"));

    app.failWith = null;
    relay.relay();
    assertEquals(dispatchedBefore + 1, dispatches());
  }

  private double counter(String name) {
    return meters.find(name).counters().stream().mapToDouble(c -> c.count()).sum();
  }

  private long dispatches() {
    return meters.find("persimmon.outbox.dispatch").timers().stream().mapToLong(t -> t.count()).sum();
  }

  @Test
  void aPermanentFailureIsDeadLetteredAtOnceAndCanBeReplayed() {
    publish(new OrderPlaced("o-1", 1));
    app.failWith = new PermanentDispatchException("no such consumer");
    relay.relay();
    Map<String, Object> dead = row("persimmon_dead_letter", "id");
    assertEquals("PERMANENT", dead.get("REASON"));

    app.failWith = null;
    assertTrue(store.replay(dead.get("EVENT_ID").toString(), Instant.now()));
    assertFalse(store.replay("nope", Instant.now()));
    assertEquals(0, count("persimmon_dead_letter"));
    relay.relay();
    assertEquals(1, app.received.size());
  }

  @Test
  void eventsOfOneSubjectStayInOrderBehindAFailedOne() {
    publish(new OrderPlaced("o-1", 1));
    publish(new OrderPlaced("o-1", 2));
    publish(new OrderPlaced("o-2", 9));
    app.failWith = new IllegalStateException("first one fails");
    assertEquals(2, relay.relay(), "the second o-1 event waits behind the first; o-2 is independent");
    app.failWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    while (relay.relay() > 0) {}
    List<Integer> o1 =
        app.received.stream().filter(e -> e.subject().equals("o-1")).map(e -> e.payload().lines()).toList();
    assertEquals(List.of(1, 2), o1);
    assertEquals(3, app.received.size());
  }

  /** Several instances poll at once: the two-step claim must hand each row to exactly one of them. */
  @Test
  void concurrentClaimsLeaseEveryRowExactlyOnce() throws Exception {
    int rows = 60;
    for (int i = 0; i < rows; i++) {
      publish(new OrderPlaced("o-" + i, 1));
    }
    AtomicInteger total = new AtomicInteger();
    Set<String> seen = ConcurrentHashMap.newKeySet();
    List<String> duplicates = new java.util.concurrent.CopyOnWriteArrayList<>();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Future<?>> workers = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        workers.add(pool.submit(() -> {
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
          while (total.get() < rows && System.nanoTime() < deadline) {
            Instant now = Instant.now();
            for (OutboxMessage m : store.claim(now, now, 10, 5, UUID.randomUUID().toString(), now.plus(Duration.ofMinutes(5)))) {
              if (!seen.add(m.eventId())) {
                duplicates.add(m.eventId());
              }
              total.incrementAndGet();
            }
          }
        }));
      }
      for (Future<?> worker : workers) {
        worker.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(List.of(), duplicates, "no row leased twice");
    assertEquals(rows, seen.size(), "every row leased");
  }

  /** Workers in one process claim concurrently: one subject's rows are never in flight together, and each is handled in order. */
  @Test
  void concurrentWorkersNeverHoldTwoRowsOfOneSubject() throws Exception {
    int subjects = 20;
    int perSubject = 3;
    for (int n = 1; n <= perSubject; n++) {
      for (int i = 0; i < subjects; i++) {
        publish(new OrderPlaced("o-" + i, n));
      }
    }
    int rows = subjects * perSubject;
    Map<String, String> inFlight = new ConcurrentHashMap<>();
    Map<String, List<Integer>> handled = new ConcurrentHashMap<>();
    List<String> overlaps = new java.util.concurrent.CopyOnWriteArrayList<>();
    AtomicInteger sent = new AtomicInteger();
    AtomicInteger claims = new AtomicInteger();
    AtomicInteger emptyClaims = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Future<?>> workers = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        workers.add(pool.submit(() -> {
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
          while (sent.get() < rows && System.nanoTime() < deadline) {
            Instant now = Instant.now();
            String token = UUID.randomUUID().toString();
            List<OutboxMessage> batch = store.claim(now, now, 10, 5, token, now.plus(Duration.ofMinutes(5)));
            claims.incrementAndGet();
            if (batch.isEmpty()) {
              emptyClaims.incrementAndGet();
              continue;
            }
            for (OutboxMessage m : batch) {
              if (inFlight.putIfAbsent(m.subject(), m.eventId()) != null) {
                overlaps.add(m.subject());
              }
            }
            try {
              Thread.sleep(5);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              return;
            }
            for (OutboxMessage m : batch) {
              handled.computeIfAbsent(m.subject(), k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                  .add(m.payload().contains("\"lines\":1") ? 1 : m.payload().contains("\"lines\":2") ? 2 : 3);
              inFlight.remove(m.subject(), m.eventId());
            }
            batch.forEach(m -> store.markSent(m.eventId(), token, Instant.now()));
            sent.addAndGet(batch.size());
          }
        }));
      }
      for (Future<?> worker : workers) {
        worker.get(40, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(List.of(), overlaps, "no subject in flight twice");
    assertEquals(rows, sent.get());
    handled.forEach((subject, order) -> assertEquals(List.of(1, 2, 3), order, subject + " handled in order"));
  }

  /** The poller's workers: a slow row holds one of them while the others keep delivering. */
  @Test
  void aSlowRowHoldsOneWorkerWhileTheOthersKeepDelivering() throws Exception {
    app.gate = new java.util.concurrent.CountDownLatch(1);
    app.gatedSubject = "o-slow";
    publish(new OrderPlaced("o-slow", 1));
    publish(new OrderPlaced("o-fast", 1));
    OutboxAutoConfiguration.RelayPoller poller = new OutboxAutoConfiguration.RelayPoller(relay, 2, 100, Duration.ofMillis(20));
    poller.start();
    try {
      await(() -> app.received.stream().anyMatch(e -> e.subject().equals("o-fast")), "o-fast delivered while o-slow waits");
      assertTrue(app.received.stream().noneMatch(e -> e.subject().equals("o-slow")));
      publish(new OrderPlaced("o-later", 1));
      await(() -> app.received.stream().anyMatch(e -> e.subject().equals("o-later")), "a row written later is claimed too");
      app.gate.countDown();
      await(() -> app.received.size() == 3, "o-slow finishes");
      await(() -> count("persimmon_outbox") == jdbc.queryForObject(
          "SELECT COUNT(*) FROM persimmon_outbox WHERE sent = TRUE", Integer.class), "every row marked sent");
    } finally {
      app.gate.countDown();
      poller.stop();
    }
    assertEquals(false, poller.isRunning());
  }

  /** The store, its {@code method} throwing an {@code Error} the first time; {@code calls} counts the times. */
  private OutboxStore failingOnce(String method, AtomicInteger calls) {
    return (OutboxStore) java.lang.reflect.Proxy.newProxyInstance(
        getClass().getClassLoader(), new Class<?>[] {OutboxStore.class}, (proxy, called, args) -> {
          if (called.getName().equals(method) && calls.incrementAndGet() == 1) {
            throw new NoClassDefFoundError("com/example/Missing");
          }
          try {
            return called.invoke(store, args);
          } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
          }
        });
  }

  private OutboxRelay relayOver(OutboxStore other, OutboxProperties settings) {
    return new OutboxRelay(
        other, dispatcher, FailureClassifier.DEFAULT, new RetryBackoff(Duration.ofSeconds(1), Duration.ofMinutes(1)),
        java.time.Clock.systemUTC(), settings, TraceContextCarrier.NOOP, outboxMetrics);
  }

  @Test
  void aClaimThatFailsWithAnErrorDoesNotStopThePoller() throws Exception {
    publish(new OrderPlaced("o-1", 1));
    OutboxRelay flaky = relayOver(failingOnce("claim", new AtomicInteger()), properties);
    OutboxAutoConfiguration.RelayPoller poller = new OutboxAutoConfiguration.RelayPoller(flaky, 1, 100, Duration.ofMillis(20));
    poller.start();
    try {
      await(() -> app.received.size() == 1, "o-1 delivered by a later claim");
    } finally {
      poller.stop();
    }
  }

  @Test
  void aRenewalThatFailsWithAnErrorIsFollowedByTheNextOne() throws Exception {
    OutboxProperties shortLease = new OutboxProperties(
        properties.batchSize(), 1, properties.maxAttempts(), properties.unknownTypeWait(), properties.pollDelay(), Duration.ofSeconds(3),
        properties.stuckAfter(), properties.shutdownTimeout(), properties.retry(), properties.cleanup(), properties.routes());
    AtomicInteger renewals = new AtomicInteger();
    OutboxRelay flaky = relayOver(failingOnce("renew", renewals), shortLease);
    OutboxAutoConfiguration.RelayPoller poller = new OutboxAutoConfiguration.RelayPoller(flaky, 1, 100, Duration.ofMillis(200));
    poller.start();
    try {
      await(() -> renewals.get() >= 2, "a second renewal, or the rows held would lose their leases");
    } finally {
      poller.stop();
    }
  }

  private static void await(java.util.function.BooleanSupplier condition, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out: " + what);
      }
      Thread.sleep(10);
    }
  }

  @Test
  void aRedeliveredRowIsSkippedByTheInbox() {
    publish(new OrderPlaced("o-1", 1));
    relay.relay();
    jdbc.update("UPDATE persimmon_outbox SET sent = FALSE, sent_at = NULL");
    relay.relay();
    assertEquals(1, app.received.size());
    assertEquals(1, billing.invoiced.size());
    assertEquals(
        List.of("billing", "inventory", "shop-monolith"),
        jdbc.queryForList("SELECT consumer FROM persimmon_inbox ORDER BY consumer", String.class),
        "one inbox record per listening context; a listener outside any context counts as the deployable");
  }

  @Test
  void aFailingContextIsRetriedAloneAndNeverRollsBackAnother() {
    publish(new OrderPlaced("o-1", 1));
    inventory.failWith = new IllegalStateException("inventory bug");
    relay.relay();
    assertEquals(List.of("o-1"), billing.invoiced, "billing committed although inventory failed");
    assertEquals(1, row("persimmon_outbox", "id").get("ATTEMPTS"));

    inventory.failWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    assertEquals(List.of("o-1"), billing.invoiced, "the retry skipped billing");
    assertEquals(List.of("o-1"), inventory.reserved);
    assertEquals(1, app.received.size());
    assertEquals(true, row("persimmon_outbox", "id").get("SENT"));
  }

  @Test
  void aContextThatFailsForGoodNeverKeepsTheEventFromTheContextsAfterIt() {
    publish(new OrderPlaced("o-1", 1));
    inventory.failWith = new PermanentDispatchException("inventory refuses o-1");
    relay.relay();
    assertEquals(1, app.received.size(), "shop-monolith, after inventory in name order, still got the event");
    assertEquals(List.of("o-1"), billing.invoiced);
    Map<String, Object> letter = row("persimmon_dead_letter", "id");
    assertEquals("PERMANENT", letter.get("REASON"));
    assertTrue(((String) letter.get("LAST_ERROR")).contains("[inventory]"), "the dead letter names the failing context");

    inventory.failWith = null;
    store.replay((String) letter.get("EVENT_ID"), Instant.now());
    relay.relay();
    assertEquals(List.of("o-1"), inventory.reserved, "a replay runs the context that failed");
    assertEquals(1, app.received.size(), "and skips the ones that succeeded");
    assertEquals(List.of("o-1"), billing.invoiced);
  }

  @Test
  void oneContextFailingForGoodDoesNotStopAnotherContextsRetries() {
    publish(new OrderPlaced("o-1", 1));
    inventory.failWith = new PermanentDispatchException("inventory refuses o-1");
    app.failWith = new IllegalStateException("shop-monolith briefly down");
    relay.relay();
    assertEquals(0, count("persimmon_dead_letter"), "a retryable failure keeps the row for a retry");
    assertEquals(1, row("persimmon_outbox", "id").get("ATTEMPTS"));

    app.failWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL");
    relay.relay();
    assertEquals(1, app.received.size(), "the retry delivered to shop-monolith");
    assertEquals("PERMANENT", row("persimmon_dead_letter", "id").get("REASON"), "only inventory is left, and it fails for good");
  }

  @Test
  void aLostOptimisticLockIsRetriedInPlaceBeforeTheRowBacksOff() {
    publish(new OrderPlaced("o-1", 1));
    inventory.conflictsLeft = 3;
    relay.relay();
    assertEquals(List.of("o-1"), inventory.reserved, "three conflicts, the fourth try wins, in the same attempt");
    assertEquals(true, row("persimmon_outbox", "id").get("SENT"));
    assertEquals(0, row("persimmon_outbox", "id").get("ATTEMPTS"));
    assertEquals(1, app.received.size());

    publish(new OrderPlaced("o-2", 1));
    inventory.conflictsLeft = 4;
    relay.relay();
    assertEquals(List.of("o-1"), inventory.reserved, "a fourth conflict leaves it to the outbox's backoff");
    assertEquals(1, jdbc.queryForObject("SELECT attempts FROM persimmon_outbox WHERE subject = 'o-2'", Integer.class));
  }

  @Test
  void aRoutedEventIsDeadLetteredWhileNoBrokerDispatcherIsPresent() {
    publish(new OrderShipped("o-1"));
    assertEquals("ordering.events", row("persimmon_outbox", "id").get("DESTINATION"));
    relay.relay();
    assertEquals("PERMANENT", row("persimmon_dead_letter", "id").get("REASON"));
  }

  @Test
  void cleanupDeletesOnlySentRowsOlderThanTheCutoff() {
    publish(new OrderPlaced("o-1", 1));
    publish(new OrderPlaced("o-2", 1));
    relay.relay();
    jdbc.update("UPDATE persimmon_outbox SET sent_at = ? WHERE subject = 'o-1'",
        java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(30))));
    assertEquals(1, store.deleteSentBefore(Instant.now().minus(Duration.ofDays(7)), 100));
    assertEquals(1, count("persimmon_outbox"));
  }

  @Test
  void cleanupDeletesTheOldestInboxRecordsInBatches() {
    for (int i = 0; i < 5; i++) {
      publish(new OrderPlaced("o-" + i, 1));
    }
    relay.relay();
    int perEvent = count("persimmon_inbox") / 5;
    jdbc.update("UPDATE persimmon_inbox SET processed_at = ?",
        java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(60))));
    jdbc.update("UPDATE persimmon_inbox SET processed_at = ? WHERE message_key IN"
        + " (SELECT event_id FROM persimmon_outbox WHERE subject = 'o-4')",
        java.sql.Timestamp.from(Instant.now()));
    Instant cutoff = Instant.now().minus(Duration.ofDays(30));
    assertEquals(4 * perEvent, store.deleteInboxBefore(cutoff, 1), "one timestamp shared by the old rows: all of them go");
    assertEquals(0, store.deleteInboxBefore(cutoff, 100));
    assertEquals(perEvent, count("persimmon_inbox"), "the fresh event's records stay");
  }

  /** A relay whose due times follow {@code due} and whose leases follow {@code leases}. */
  private OutboxRelay relayOn(java.time.Clock due, java.time.Clock leases) {
    return new OutboxRelay(
        store, dispatcher, FailureClassifier.DEFAULT,
        new RetryBackoff(properties.retry().baseBackoff(), properties.retry().maxBackoff()),
        due, properties, TraceContextCarrier.NOOP, outboxMetrics, leases);
  }

  /** A wall clock the test moves. */
  static final class MovableClock extends java.time.Clock {
    private volatile Instant now;

    MovableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    @Override
    public java.time.Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void aScheduledCommandWithASubjectWaitsBehindItsSubjectsEarlierRows() {
    publish(new OrderPlaced("o-1", 1));
    tx.executeWithoutResult(s -> scheduler.schedule(new CancelOrder("o-1"), Instant.now().minusSeconds(1), CommandContext.root("c"), "o-1"));
    app.failWith = new IllegalStateException("down");
    assertEquals(1, relay.relay(), "the event is claimed; the due command waits behind it");
    assertEquals(List.of(), app.cancelled);

    app.failWith = null;
    jdbc.update("UPDATE persimmon_outbox SET next_attempt_at = NULL WHERE source <> ?", ScheduledCommandWriter.SOURCE);
    assertEquals(1, relay.relay(), "the event's retry, alone");
    assertEquals(List.of(), app.cancelled);
    assertEquals(1, relay.relay());
    assertEquals(1, app.cancelled.size());
  }

  @Test
  void aCommandScheduledForLaterJoinsItsSubjectsQueueOnlyWhenDue() {
    tx.executeWithoutResult(s -> scheduler.schedule(new CancelOrder("o-1"), Instant.now().plus(Duration.ofHours(1)), CommandContext.root("c"), "o-1"));
    publish(new OrderPlaced("o-1", 1));
    assertEquals(1, relay.relay(), "the event written after it is not held by a command due in an hour");
    assertEquals(1, app.received.size());
    assertEquals(0.0, meters.get("persimmon.outbox.lag.seconds").gauge().value(), "a command not yet due is no backlog");
  }

  @Test
  void aWorkerWhoseRowWasTakenOverCanNeitherFinishRetryNorDeadLetterIt() {
    publish(new OrderPlaced("o-1", 1));
    Instant now = Instant.now();
    OutboxMessage row = store.claim(now, now, 10, 10, "A", now.plusSeconds(1)).get(0);
    Instant later = now.plusSeconds(2);
    assertEquals(1, store.claim(later, later, 10, 10, "B", later.plus(Duration.ofMinutes(5))).size());

    assertFalse(store.markSent(row.eventId(), "A", later));
    assertFalse(store.scheduleRetry(row.eventId(), "A", later));
    assertFalse(store.deadLetter(row, "A", 1, OutboxStore.DeadLetterReason.PERMANENT, "x", later));
    Map<String, Object> held = row("persimmon_outbox", "id");
    assertEquals("B", held.get("LEASE_TOKEN"));
    assertEquals(false, held.get("SENT"));
    assertEquals(0, held.get("ATTEMPTS"));
    assertEquals(0, count("persimmon_dead_letter"));
    assertTrue(store.markSent(row.eventId(), "B", later), "the holder finishes it");
  }

  @Test
  void aDomainClockMovedPastTheLeaseNeverTakesALiveRow() {
    publish(new OrderPlaced("o-1", 1));
    java.time.Clock wall = java.time.Clock.systemUTC();
    assertEquals(1, relayOn(wall, wall).claim(10).rows().size());
    OutboxRelay dayAhead = relayOn(java.time.Clock.offset(wall, Duration.ofDays(1)), wall);
    assertEquals(List.of(), dayAhead.claim(10).rows(), "the lease runs on the wall clock, not the domain one");
  }

  @Test
  void aRowStillBeingDeliveredKeepsItsLeaseAndIsReportedOnceItRunsLong() throws Exception {
    MovableClock wall = new MovableClock(Instant.now());
    OutboxRelay mine = relayOn(java.time.Clock.systemUTC(), wall);
    app.gate = new java.util.concurrent.CountDownLatch(1);
    app.gatedSubject = "o-1";
    publish(new OrderPlaced("o-1", 1));
    OutboxRelay.Claim claim = mine.claim(10);
    ExecutorService thread = Executors.newSingleThreadExecutor();
    try {
      Future<?> delivering = thread.submit(() -> mine.deliver(claim.rows().get(0), claim.token()));
      assertTrue(app.atGate.tryAcquire(10, TimeUnit.SECONDS), "the delivery is running");
      double stuckBefore = counter("persimmon.outbox.stuck");
      wall.advance(Duration.ofMinutes(4));
      mine.renewLeases();
      wall.advance(Duration.ofMinutes(2));
      assertEquals(List.of(), relayOn(java.time.Clock.systemUTC(), wall).claim(10).rows(),
          "six minutes in, a five-minute lease renewed at four still holds");
      mine.renewLeases();
      mine.renewLeases();
      assertEquals(stuckBefore + 1, counter("persimmon.outbox.stuck"), "running past stuck-after is reported once");

      app.gate.countDown();
      delivering.get(10, TimeUnit.SECONDS);
      assertEquals(true, row("persimmon_outbox", "id").get("SENT"));
    } finally {
      app.gate.countDown();
      thread.shutdownNow();
    }
  }

  @Test
  void stoppingThePollerWaitsForARunningRowNoLongerThanTheShutdownTimeout() throws Exception {
    app.gate = new java.util.concurrent.CountDownLatch(1);
    app.gatedSubject = "o-1";
    publish(new OrderPlaced("o-1", 1));
    OutboxAutoConfiguration.RelayPoller poller =
        new OutboxAutoConfiguration.RelayPoller(relay, 1, 100, Duration.ofMillis(20), Duration.ofMillis(300));
    poller.start();
    try {
      await(() -> jdbc.queryForObject("SELECT COUNT(*) FROM persimmon_outbox WHERE lease_token IS NOT NULL", Integer.class) == 1,
          "o-1 leased");
      long started = System.nanoTime();
      poller.stop();
      long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      assertTrue(took >= 250 && took < 5000, "stop waited about the shutdown timeout, not 30s: " + took + "ms");
    } finally {
      app.gate.countDown();
      await(() -> app.received.size() == 1, "o-1 finishes after stop");
    }
  }

  @Test
  void cleanupKeepsTheInboxRecordsOfADeadLetterSoItsReplaySkipsTheContextsThatSucceeded() {
    publish(new OrderPlaced("o-1", 1));
    inventory.failWith = new PermanentDispatchException("inventory refuses o-1");
    relay.relay();
    String eventId = (String) row("persimmon_dead_letter", "id").get("EVENT_ID");
    jdbc.update("UPDATE persimmon_inbox SET processed_at = ?", java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(60))));
    assertEquals(0, store.deleteInboxBefore(Instant.now().minus(Duration.ofDays(30)), 100), "kept while the dead letter may be replayed");

    inventory.failWith = null;
    store.replay(eventId, Instant.now());
    relay.relay();
    assertEquals(List.of("o-1"), billing.invoiced, "billing, which had succeeded, is not run again");
    assertEquals(List.of("o-1"), inventory.reserved);
  }
}
