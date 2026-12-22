package com.persimmon.ddd.outbox;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import com.persimmon.ddd.application.Command;
import com.persimmon.ddd.application.CommandBus;
import com.persimmon.ddd.application.CommandContext;
import com.persimmon.ddd.application.ConcurrencyConflictException;
import com.persimmon.ddd.application.ContextNames;
import com.persimmon.ddd.application.EventEnvelope;
import com.persimmon.ddd.application.IntegrationEvent;
import com.persimmon.ddd.application.ManagesOwnTransactions;
import com.persimmon.ddd.application.TenantContext;
import com.persimmon.ddd.application.TenantId;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationListenerMethodAdapter;
import org.springframework.context.event.GenericApplicationListener;
import org.springframework.context.event.GenericApplicationListenerAdapter;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.ClassUtils;

/**
 * Delivers to this process's listeners as an {@code EventEnvelope<T>}, one bounded context at a
 * time: each context's listeners run in their own transaction with their own inbox record, so a
 * context whose listener fails is retried alone and never rolls back or re-runs another's work,
 * exactly as if it were a service of its own. Every context gets every attempt: one that fails, even
 * for good, never keeps the event from the others. The attempt then fails with the first retryable
 * failure, else the first one, the rest suppressed on it with the failing contexts' names; contexts
 * already recorded in the inbox are skipped on a retry or a replay. A context that loses an
 * optimistic lock ({@link ConcurrencyConflictException}) is run again at once in a fresh
 * transaction, inbox check included, up to {@code conflictRetries} times, before the row backs
 * off; a {@link ManagesOwnTransactions} command never is. Listeners run under the tenant the row was written
 * for; registered upcasters move an older payload to the newest version first. A broker module
 * hands records it received to {@link #dispatch} too, so both legs deliver the same way. A
 * scheduled command row is sent on the command bus under the same guard, recorded for the
 * command's context, as a child of the context that scheduled it. A {@link ManagesOwnTransactions}
 * command holds no transaction while its handler runs: the inbox is read before and recorded after,
 * each in a short transaction of its own, so a crash in between delivers it again.
 */
public class InProcessOutboxDispatcher implements OutboxDispatcher {
  private static final Logger log = LoggerFactory.getLogger(InProcessOutboxDispatcher.class);
  private final ApplicationContext application;
  private final JsonMapper json;
  private final IntegrationEventCatalog catalog;
  private final OutboxStore store;
  private final TransactionOperations transactions;
  private final Clock clock;
  private final ContextNames contexts;
  private final Upcasters upcasters;
  private final CommandBus commands;
  private final CommandCatalog commandCatalog;
  private final FailureClassifier failures;
  private final int conflictRetries;

  /** One context's listeners for one event type. */
  private record Delivery(String consumer, List<GenericApplicationListener> listeners) {}

  public InProcessOutboxDispatcher(
      ApplicationContext application,
      JsonMapper json,
      IntegrationEventCatalog catalog,
      OutboxStore store,
      TransactionOperations transactions,
      Clock clock,
      ContextNames contexts,
      Upcasters upcasters,
      CommandBus commands,
      CommandCatalog commandCatalog) {
    this(application, json, catalog, store, transactions, clock, contexts, upcasters, commands, commandCatalog,
        FailureClassifier.DEFAULT, 3);
  }

  /**
   * {@code failures} picks which context's failure the attempt fails with: a retryable one first.
   * {@code conflictRetries} is how often a context that lost an optimistic lock runs again at once.
   */
  public InProcessOutboxDispatcher(
      ApplicationContext application,
      JsonMapper json,
      IntegrationEventCatalog catalog,
      OutboxStore store,
      TransactionOperations transactions,
      Clock clock,
      ContextNames contexts,
      Upcasters upcasters,
      CommandBus commands,
      CommandCatalog commandCatalog,
      FailureClassifier failures,
      int conflictRetries) {
    this.failures = failures;
    this.conflictRetries = conflictRetries;
    this.application = application;
    this.json = json;
    this.catalog = catalog;
    this.store = store;
    this.transactions = transactions;
    this.clock = clock;
    this.contexts = contexts;
    this.upcasters = upcasters;
    this.commands = commands;
    this.commandCatalog = commandCatalog;
  }

  /** Whether this process has a class for the contract; a broker consumer skips what it has none for. */
  public boolean knows(String type, int version) {
    return catalog.lookup(type, version).isPresent();
  }

  @Override
  public boolean reachesExternalTargets() {
    return false;
  }

  @Override
  public void dispatch(OutboxMessage message) {
    if (ScheduledCommandWriter.SOURCE.equals(message.source())) {
      Class<? extends Command<?>> type =
          commandCatalog
              .lookup(message.type())
              .orElseThrow(() -> new PermanentDispatchException("no local command class for " + message.type()));
      Command<?> command;
      try {
        command = json.readValue(message.payload(), type);
      } catch (JacksonException e) {
        throw new PermanentDispatchException("unreadable payload of " + message.eventId() + ": " + e);
      }
      CommandContext cause = new CommandContext(message.eventId(), message.correlationId(), message.causationId());
      String consumer = contexts.of(type.getName());
      if (command instanceof ManagesOwnTransactions) {
        atLeastOnceUnderTenant(consumer, message, () -> commands.send(command, cause));
      } else {
        onceUnderTenant(consumer, message, () -> commands.send(command, cause));
      }
      return;
    }
    Class<? extends IntegrationEvent> type =
        catalog
            .lookup(message.type(), message.version())
            .orElseThrow(
                () ->
                    new PermanentDispatchException(
                        "no local class for " + message.type() + " v" + message.version()));
    IntegrationEvent payload;
    try {
      payload = upcasters.apply(json.readValue(message.payload(), type));
    } catch (JacksonException e) {
      throw new PermanentDispatchException("unreadable payload of " + message.eventId() + ": " + e);
    }
    Class<? extends IntegrationEvent> delivered = payload.getClass();
    EventEnvelope<IntegrationEvent> envelope =
        new EventEnvelope<>(
            message.eventId(),
            message.source(),
            message.type(),
            delivered == type ? message.version() : IntegrationEvent.contractOf(delivered).version(),
            message.occurredAt(),
            message.subject(),
            message.tenantId(),
            message.correlationId(),
            message.causationId(),
            payload);
    PayloadApplicationEvent<?> event = new PayloadApplicationEvent<>(this, envelope, envelopeType(delivered));
    Map<String, Throwable> failed = new LinkedHashMap<>();
    for (Delivery delivery : deliveriesFor(delivered)) {
      try {
        onceUnderTenant(
            delivery.consumer(), message, () -> delivery.listeners().forEach(l -> l.onApplicationEvent(event)));
      } catch (RuntimeException | Error e) {
        failed.put(delivery.consumer(), e);
      }
    }
    if (failed.isEmpty()) {
      return;
    }
    Throwable thrown =
        failed.values().stream().filter(e -> !failures.isPermanent(e)).findFirst().orElse(failed.values().iterator().next());
    thrown.addSuppressed(new FailedContexts(failed.keySet()));
    failed.values().stream().filter(e -> e != thrown).forEach(thrown::addSuppressed);
    if (thrown instanceof Error error) {
      throw error;
    }
    throw (RuntimeException) thrown;
  }

  /** Names the contexts whose listeners failed on this attempt; suppressed on the failure the attempt throws. */
  static final class FailedContexts extends RuntimeException {
    FailedContexts(Set<String> contexts) {
      super("failed in contexts " + contexts, null, false, false);
    }
  }

  /** In one transaction with the inbox check, under the row's tenant; a row the consumer saw before is skipped. */
  private void onceUnderTenant(String consumer, OutboxMessage message, Runnable delivery) {
    for (int attempt = 0; ; attempt++) {
      try {
        TenantContext.runAs(
            new TenantId(message.tenantId()),
            () ->
                transactions.executeWithoutResult(
                    status -> {
                      if (!store.seenBefore(consumer, message.source(), message.eventId(), clock.instant())) {
                        delivery.run();
                      }
                    }));
        return;
      } catch (ConcurrencyConflictException e) {
        if (attempt >= conflictRetries) {
          throw e;
        }
        log.info("{} for context {} lost an optimistic lock, retry {}/{}",
            message.eventId(), consumer, attempt + 1, conflictRetries);
      }
    }
  }

  /** Under the row's tenant, outside any transaction; the inbox is read before and recorded after, so a crash in between runs it again. */
  private void atLeastOnceUnderTenant(String consumer, OutboxMessage message, Runnable delivery) {
    TenantContext.runAs(
        new TenantId(message.tenantId()),
        () -> {
          if (Boolean.TRUE.equals(transactions.execute(status -> store.seen(consumer, message.source(), message.eventId())))) {
            return;
          }
          delivery.run();
          transactions.executeWithoutResult(status -> store.seenBefore(consumer, message.source(), message.eventId(), clock.instant()));
        });
  }

  /** The listeners of {@code EventEnvelope<delivered>}, grouped by context in name order, ordered within one. Looked up per delivery, so a listener registered late is not missed. */
  private List<Delivery> deliveriesFor(Class<?> delivered) {
    ResolvableType eventType = ResolvableType.forClassWithGenerics(PayloadApplicationEvent.class, envelopeType(delivered));
    Map<String, List<GenericApplicationListener>> byConsumer = new TreeMap<>();
    for (ApplicationListener<?> listener : allListeners()) {
      GenericApplicationListener generic =
          listener instanceof GenericApplicationListener g ? g : new GenericApplicationListenerAdapter(listener);
      if (generic.supportsEventType(eventType) && generic.supportsSourceType(getClass())) {
        byConsumer.computeIfAbsent(contexts.of(ownerOf(listener)), k -> new ArrayList<>()).add(generic);
      }
    }
    byConsumer.values().forEach(AnnotationAwareOrderComparator::sort);
    return byConsumer.entrySet().stream().map(e -> new Delivery(e.getKey(), List.copyOf(e.getValue()))).toList();
  }

  /** {@code @EventListener} methods are registered on the context; {@code ApplicationListener} beans are not. */
  private Set<ApplicationListener<?>> allListeners() {
    Set<ApplicationListener<?>> all = new LinkedHashSet<>();
    if (application instanceof AbstractApplicationContext concrete) {
      all.addAll(concrete.getApplicationListeners());
    }
    application.getBeansOfType(ApplicationListener.class).values().forEach(all::add);
    return all;
  }

  /** The class that declares the listener: from the default listener id {@code pkg.Class.method(params)} or the bean class. */
  private static String ownerOf(ApplicationListener<?> listener) {
    if (listener instanceof ApplicationListenerMethodAdapter adapter) {
      String id = adapter.getListenerId();
      int params = id.indexOf('(');
      int method = params < 0 ? -1 : id.lastIndexOf('.', params);
      if (method > 0) {
        return id.substring(0, method);
      }
    }
    return ClassUtils.getUserClass(listener).getName();
  }

  private static ResolvableType envelopeType(Class<?> delivered) {
    return ResolvableType.forClassWithGenerics(EventEnvelope.class, delivered);
  }

}
