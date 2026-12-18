---
name: persimmon-ddd
description: The conventions of this persimmon-ddd modular monolith - where each kind of class lives, how a bounded context talks to another, how to add an aggregate, command, query, integration event or scheduled command, and which checks decide. Use before writing or changing any Java under the context directories, when adding a context, or when ArchitectureTest fails.
---

# persimmon-ddd in this project

Framework: `persimmon-ddd` (`com.persimmon.ddd`). Full guide:
https://github.com/ryan-alexander-zhang/persimmon-java-ddd/blob/main/GUIDE.md. `ordering/` is the
worked example; copy its shapes.

## Where things live

A bounded context is a directory of five Maven modules and one package: `<context>/<context>-<layer>`,
package `com.example.app.<context>.<layer>`. The first package segment under `com.example.app` *is*
the context name; ArchUnit and the outbox both key on it.

One aggregate: keep each layer package flat, like `ordering/`. Several aggregates: split each layer
by aggregate, `com.example.app.<context>.<layer>.<aggregate>` (`billing.domain.invoice`,
`billing.application.invoice`, `billing.infrastructure.invoice`). What spans aggregates, such as
the `ErrorCode` enum, stays in the layer package. Never put the aggregate before the layer.

| layer | holds | may depend on |
|---|---|---|
| `domain` | `@AggregateRoot` extending `AbstractAggregateRoot`, `@ValueObject` records/enums, `DomainEvent` records, `Invariant`s, an `ErrorCode` enum, `@Repository` port interfaces | `persimmon-ddd-core`, JDK |
| `api` | `IntegrationEvent` records with `@EventType(context, name, version)`, call interfaces plus record DTOs. Interfaces, records, enums only | `persimmon-ddd-application` |
| `application` | `Command<R>` / `Query<R>` records, `CommandHandler` / `QueryHandler` beans, `@ReadModel` records, read-side ports, `@DomainEventHandler` classes, implementations of this context's `api` interfaces | `domain`, `api` |
| `infrastructure` | `@TableName` rows with `@TableId` and `@Version Long`, mappers, `MybatisPlusAggregateRepository` subclasses, read-side port implementations, `src/main/resources/db/migration/<context>/V<yyyyMMddNNN>__*.sql` | `application` |
| `adapter` | `@RestController`s, `@EventListener` on `EventEnvelope<T>` for other contexts' events | `application` |

`start/` assembles the contexts: `Application`, `application.yaml`, `ArchitectureTest`,
`OrderingFlowTest`. A new context: `persimmon new --context <name>` from the project root, then
fill the packages. Never add a module by hand.

## Rules the tests enforce

- Another context is used only through its `-api` module. Never import `other.domain`,
  `other.application`, `other.infrastructure`; never read its tables.
- The domain imports nothing from Spring, MyBatis, Jackson or other persimmon modules, and never
  calls `Instant.now()`, `UUID.randomUUID()` or `new Random()`: time and ids come in as arguments.
- Aggregates hold other aggregates' ids, not the aggregates. Value objects are records or enums.
- Commands, queries and their handlers live in `application`; one handler per command; a handler
  never injects another command handler (send a command instead).
- Controllers and query results never expose an aggregate or entity; return `@ReadModel` records.
- Repository ports are interfaces in `domain`, implemented in `infrastructure`; adapters go through
  the application layer, never a repository.
- Constructor injection only. No `@Autowired` or `@Value` on fields.
- Only the persistence layer advances `version`; never call `versionAdvanced()` yourself.
- `@TableName` rows stay in `infrastructure`. `..api..` holds only interfaces, records, enums.

`mvn test` runs them all. When `ArchitectureTest` fails, the message names the rule; fix the code
to the rule, do not relax the rule.

## How to

**Aggregate.** Static factory raises events and checks invariants (`checkInvariant`,
`registerEvent`); `reconstitute` does neither and calls `restoreVersion`. State changes go through
a `Transitions<Status>` table, each disallowed move with its `ErrorCode`.

**Command.** Record implementing `Command<R>` with Jakarta validation annotations, a `@Component`
`CommandHandler<C, R>`: load through the port, call the aggregate, `save`, publish an integration
event if other contexts care (`events.publish(event, context)`), return. Throw
`EntityNotFoundException(code, message)` for a missing aggregate. The chain around a handler:
logging, validation, retry of a lost optimistic lock (3 times, fresh transactions), transaction.
Always pass the `CommandContext` on: `bus.send(child, context)`, `events.publish(event, context)`.
Under an `Idempotency-Key` the key is taken exactly when the request's outermost command commits;
never make it a `ManagesOwnTransactions` command (refused under a key).

**Call outside the store.** An HTTP call, a provider, SMTP, another DataSource or a nested
command's own transaction is not undone by a rollback, and a repeat makes it again. Pass the callee a
key derived from the request's `Idempotency-Key`, the same request's key always deriving the same
one, which the callee keeps (and refuses with other parameters); or make the call after the commit
through the outbox (integration event or scheduled command). Only an effect that does no harm made
twice (an SMS whose first code is void) may instead be called synchronously, throwing
`OutcomeUnknownException(message, cause)` if the store then fails (answered 500
`store.outcome-unknown`, never resent on its own). Never for money or anything else that must not
happen twice. A callee's timeout or
missing answer is unknown, never "nothing done". GUIDE: "Effects outside the store".

**Query.** Record implementing `Query<R>`, `QueryHandler<Q, R>` reading through a read-side port
(`OrderViews`) implemented in `infrastructure` straight over the tables. Never load the aggregate
to answer a query.

**Domain event handler.** `@Component @DomainEventHandler class X { @EventListener void on(E e) }`
in `application`: same transaction as the command. For reactions in another context use an
integration event instead.

**Integration event.** Record in `api`, `@EventType(context = "<context>", name = "<Name>",
version = 1)`, `subject()` returning the aggregate id. Consumer: `@EventListener void
on(EventEnvelope<TheEvent> e)` in the consuming context's `adapter`. Delivery is at least once,
per context in its own transaction; make the listener idempotent, and give every outside call it
makes (HTTP, SMTP, a provider) a timeout under `persimmon.ddd.outbox.stuck-after` (5m): a call that
never returns holds its row and its subject. To change the shape, bump
`version` and add an `EventUpcaster<Old, New>` bean on the consumer.

**Synchronous call across contexts.** Provider puts an interface and record DTOs in its `api`
module and implements the interface as a bean in `application` (`OrderLookup`,
`OrderLookupService`); consumer injects the interface.

**Later / deadline.** `scheduler.schedule(new Cmd(...), clock.instant().plus(d), context, aggregateId)` with
`CommandScheduler` and `java.time.Clock` injected; annotate the command `@CommandType("<context>.<Name>")`;
its handler checks the command still applies (status) and no-ops otherwise. No saga table. The last
argument is the subject: the id of the aggregate the command changes, as its integration events
carry it. The command then runs, once due, after that aggregate's earlier rows and never beside
another of them; leave it out only for a command that touches no one aggregate.

**Table.** Migration under `<context>-infrastructure/src/main/resources/db/migration/<context>/`,
a `tenant_id VARCHAR(32) NOT NULL DEFAULT '__root__'` column, and the table listed under
`persimmon.ddd.tenancy.tables` in `start/src/main/resources/application.yaml`. Row class in
`infrastructure`.

**Error.** Add to the context's `ErrorCode` enum: stable code `<context>.<kebab-name>` and an
`ErrorCategory` (`NOT_FOUND` 404, `CONFLICT` 409, `DOMAIN_RULE` 422, `VALIDATION` 400). The web
layer turns it into a problem detail; never write a `@ExceptionHandler`.

**Endpoint.** Thin: build the command or query, send it, map the result. Validation, problem
details, `X-Request-Id`, `Idempotency-Key` and OpenAPI are already wired. An endpoint that a repeat
must not run twice (one that takes or moves money, or creates what a double click would duplicate)
gets its path pattern listed under `persimmon.ddd.idempotency.require-key-paths`, so a request
without a key is refused with 400 `idempotency.key-required` instead of running unprotected. It
writes only through one command on the bus: a write through `@Transactional` or a `JdbcTemplate`
in the controller marks no key. A `ResponseRetention` bean is only for a relay to a provider, and
names its `paths()`.

**Status codes.** 503 means nothing was done: the web layer answers it only while no outermost
command of the request has committed. Any 5xx after a commit, and a commit that failed, is 500
`store.outcome-unknown`. What a caller does with each answer: GUIDE, "What each answer tells a caller".

**Called by other services.** With `persimmon-ddd-calling-services` on the classpath every context
is guarded: list each service under `persimmon.ddd.calling-services.services.<name>` with its
`credential` and `contexts`. A controller that needs the caller takes a `CallingService` parameter
(`name()`, `acting(header)`), or calls `CallingService.of(request)`; who may do what inside a
context stays the context's own check. Another service calls this one through a client built on
`persimmon-ddd-client` (GUIDE, "Calling a persimmon-ddd service").

**PMD.** `mvn verify` runs PMD (`config/pmd/ruleset.xml`, over persimmon-ddd's rules) and fails on
any finding. Fix the code; for a deliberate case put `@SuppressWarnings("PMD.RuleName")` on it with
a comment saying why it is safe; change a rule for the whole service only in `config/pmd/ruleset.xml`.

## Running

```
mvn test                              # everything, H2, ArchUnit included
mvn spring-boot:run -pl start         # /swagger-ui.html, /actuator/outbox
```

Integration events are relayed by a poller; in a test, set
`persimmon.ddd.outbox.relay-enabled=false` and call `relay.relay()` where delivery is expected.
