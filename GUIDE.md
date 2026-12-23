# Building on persimmon-ddd

How a team writes a system on these modules. The `scaffold/` project (what `persimmon new`
copies) is the worked example; every class named below exists there.

## 1. Start

```
persimmon new shop --lang java --framework ddd --group io.acme     # a modular monolith, one context
cd shop && mvn test
persimmon new --context billing                                     # adds an empty context
```

Without the CLI: import `persimmon-ddd-bom`, depend on `persimmon-ddd-spring-boot-starter`,
`-web`, `-persistence-mybatis-plus`, `-outbox`, `-flyway`, and the optional modules you want.
The artifacts are on GitHub Packages; `~/.m2/settings.xml` needs a server with id `github` and a
token with `read:packages` (see `scaffold/README.md`).

## 2. A bounded context is a package and five modules

```
<context>/
  <context>-domain          aggregates, value objects, domain events, invariants, error codes, repository ports
  <context>-api             what other contexts may compile against: integration events, call interfaces, record DTOs
  <context>-application     commands, queries, handlers, read models, domain-event handlers, ports for the read side
  <context>-infrastructure  @TableName rows, mappers, repository implementations, db/migration/<context>/
  <context>-adapter         controllers, integration-event listeners, anything that talks to the outside
```

The package is the identity: `com.acme.shop.billing.*` is the `billing` context. Two things key
on that name and nothing else: `boundedContextsShouldDependOnEachOtherOnlyThroughApi` (ArchUnit)
and the outbox's per-context delivery (section 7). Keep the first package segment under the
application's base package equal to the context name.

A context with one aggregate keeps each layer package flat. With several, split each layer by
aggregate: `com.acme.shop.billing.domain.invoice`, `...billing.domain.payment`, and the same
sub-packages under `application`, `infrastructure` and `adapter`. The layers are Maven modules, so
the layer has to come before the aggregate; the rules match `..domain..`, `..application..` and so
on at any depth, so the sub-packages need no configuration. What spans aggregates (the context's
`ErrorCode` enum, a value object two aggregates share) stays in the layer package.

The Maven graph enforces the layer arrows at compile time (`domain` sees `persimmon-ddd-core`
only; `application` sees `domain` and `api`; `infrastructure` and `adapter` see `application`).
`PersimmonDddRules.all()` in `ArchitectureTest` enforces what Maven cannot: no framework in the
domain, no ambient `Instant.now()`, aggregates by identity, records for value objects, handlers in
the right layer, constructor injection, and the rest. Run it from day one; it is cheaper to obey
than to retrofit.

## 3. Domain

```java
@AggregateRoot
public class Order extends AbstractAggregateRoot<OrderId> {
  private static final Transitions<OrderStatus> TRANSITIONS = Transitions.<OrderStatus>of()
      .allow(PLACED, CONFIRMED, OrderingErrorCode.ORDER_NOT_CONFIRMABLE)
      .allow(PLACED, CANCELLED, OrderingErrorCode.ORDER_NOT_CANCELLABLE);

  public static Order place(OrderId id, String customerId, List<OrderLine> lines) {
    Order order = new Order(id, customerId, lines, PLACED);
    order.checkInvariant(new HasAtLeastOneLine(lines));   // throws DomainException(EMPTY_ORDER)
    order.registerEvent(new OrderPlaced(id, customerId)); // a domain event, published after save
    return order;
  }

  public void confirm() {
    TRANSITIONS.check(status, CONFIRMED);                 // IllegalStateTransitionException, category CONFLICT
    status = CONFIRMED;
    registerEvent(new OrderConfirmed(id));
  }
}
```

- `ErrorCode` is an enum per context: a stable code (`ordering.order-not-found`) and an
  `ErrorCategory` that picks the HTTP status (`NOT_FOUND` 404, `CONFLICT` 409, `DOMAIN_RULE` 422,
  `VALIDATION` 400). Throw `DomainException` or a subclass with a code; the web module does the rest.
- Value objects are records or enums (`@ValueObject`). Identifiers implement `Identifier`.
- The repository port is an interface in the domain (`@Repository interface Orders`).
- Time and randomness come in as arguments or a `Clock`; the domain never reads them.
- A factory (`Order.place`) raises events and checks invariants; `reconstitute` does neither.

## 4. Application

A command is a record implementing `Command<R>`, validated with Jakarta annotations; one handler per
command, a Spring bean implementing `CommandHandler<C, R>`:

```java
public record ConfirmOrder(@NotBlank String orderId) implements Command<Void> {}

@Component
class ConfirmOrderHandler implements CommandHandler<ConfirmOrder, Void> {
  public Void handle(ConfirmOrder command, CommandContext context) {
    Order order = orders.find(new OrderId(command.orderId()))
        .orElseThrow(() -> new EntityNotFoundException(ORDER_NOT_FOUND, "no order " + command.orderId()));
    order.confirm();
    orders.save(order);                                                   // publishes OrderConfirmed
    events.publish(new OrderConfirmedEvent(order.id().value(), order.customerId()), context); // outbox row
    return null;
  }
}
```

`CommandBus.send(command)` runs the interceptor chain, outermost first:

| order | interceptor | does |
|---|---|---|
| 0 | `LoggingCommandInterceptor` | one line per command with outcome and duration |
| 100 | `ValidationCommandInterceptor` | Jakarta validation; `ConstraintViolationException` is a 400 |
| 150 | `ConflictRetryCommandInterceptor` | a `ConcurrencyConflictException` (lost optimistic lock) is run again, `persimmon.ddd.command.conflict-retries` times (3), each in a fresh transaction; never inside a caller's transaction, never a `ManagesOwnTransactions` command |
| 200 | `TransactionCommandInterceptor` | the handler, in one unit of work; a `ManagesOwnTransactions` command's, in none (section 7) |

Your own `CommandInterceptor` bean slots in by its `order()`.

- `CommandContext` is the dispatch's identity: `messageId`, `correlationId` (shared by the whole
  causal chain), `causationId`. Pass it on: `bus.send(child, context)`,
  `events.publish(event, context)`, `scheduler.schedule(command, at, context)`.
  `CommandContext.current()` is the context of the command on this thread.
- A domain-event handler (`@DomainEventHandler` class, `@EventListener void on(OrderPlaced e)`)
  runs in the same transaction as the command, after the aggregate is saved. Use it for reactions
  inside the context; for reactions in another context, publish an integration event.
- A query is a record implementing `Query<R>` with a `QueryHandler<Q, R>`; results are
  `@ReadModel` records, never the aggregate. `QueryBus.ask` validates the query's Jakarta
  annotations before its handler, as a command's are: a violation is a 400 `validation.failed`. The read side reads tables directly through its own
  port (`OrderViews`), implemented in infrastructure. `Slice`, `Page` and `Cursor` are the paging types.
- A handler that needs the clock injects `java.time.Clock`.

## 5. Infrastructure

```java
@TableName("orders")
public class OrderRow { @TableId String id; String customerId; String status; @Version Long version; }

@Repository
class MybatisOrders extends MybatisPlusAggregateRepository<Order, OrderRow> implements Orders {
  public void save(Order order) { saveAggregate(order); }   // insert or UPDATE ... WHERE id = ? AND version = ?
  protected OrderRow toRow(Order order) { ... }
  protected void saveChildren(Order order) { ... }          // child tables, replaced wholesale
}
```

`saveAggregate` writes every column itself, nulls included, advances the version, and publishes the
aggregate's domain events after the write. A column's `@TableField` holds on the update as on the
insert: its `typeHandler`, its `update` expression, its `fill`. A column the aggregate does not carry
needs one of the two that keep an update from clearing it: `fill` (`created_at`, `updated_at`) or
`updateStrategy = FieldStrategy.NEVER`. A stale version throws `ConcurrencyConflictException` (retried
by the interceptor above, else a 409); a duplicate key, in the root's row or in one `saveChildren`
writes, throws `DuplicateEntityException` (409).

Each context owns its tables and migrations: `src/main/resources/db/migration/<context>/V<yyyyMMddNNN>__<what>.sql`.
Spring Boot's Flyway runs them; `persimmon-ddd-flyway` then applies the framework's own tables
(`persimmon/db/migration/<component>/<vendor>`) in a history table per component. Supported
vendors: PostgreSQL, MySQL, H2. The framework never joins your tables and you never join another
context's; ArchUnit keeps `@TableName` rows inside their `-infrastructure` module.

## 6. Adapter

Controllers translate HTTP into commands and queries and nothing more:

```java
@PostMapping("/{id}/confirm")
ResponseEntity<Void> confirm(@PathVariable String id) {
  commands.send(new ConfirmOrder(id));
  return ResponseEntity.noContent().build();
}
```

- Every `DomainException` becomes an RFC 9457 problem detail with `code`, `title`, `status`,
  `detail`, `instance`, and `errors[]` for validation. Override title or status per code with a
  `ProblemCatalog` bean. Members a client needs besides `code` and `detail` ride on the exception:
  `throw new DomainException(code, "...").with("field", "country").with("rules", List.of("BR-36"))`
  (strings, numbers, booleans, lists, maps, records). A property named like a member the framework
  writes (`type`, `title`, `status`, `detail`, `instance`, `code`, `errors`, `requestId`,
  `traceId`) is dropped. Spring MVC's own errors keep their standard shape, except input the
  request carried wrongly: a failed `@Valid`, a `ConstraintViolationException`, an unreadable body,
  a body field, path variable or parameter of the wrong type or format, or a missing required
  parameter is one 400 with `code`
  `validation.failed` and, where a field is known, `errors[].field` (`cents`, `lines[0].qty`,
  `errors[].code` `typeMismatch` for the type cases, `required` for a missing parameter). Jackson's `ACCEPT_FLOAT_AS_INT` is off, so
  `5607.1` sent for an integer amount is that 400, never truncated to `5607`; a
  `JsonMapperBuilderCustomizer` bean named `persimmonJacksonCustomizer` replaces this. An unavailable
  dependency answers 503 `/problems/service-unavailable` instead of 500: a JDBC connection or
  timeout failure (`SQLTransientConnectionException`, `SQLNonTransientConnectionException`,
  `SQLTimeoutException`, or any `SQLException` whose SQLState is class `08` or PostgreSQL's
  `57P01`-`57P03`) or Spring's `DataAccessResourceFailureException` (incl.
  `CannotGetJdbcConnectionException`), `TransientDataAccessResourceException`,
  `QueryTimeoutException`, `CannotCreateTransactionException`, anywhere in the cause chain or, for a
  `TransactionSystemException` from a failed rollback, in its application exception's chain. It
  carries `persimmon.ddd.web.unavailable.codes.<context>` for the bounded context of the handler
  the request maps to (the first package under the application's base package), else
  `persimmon.ddd.web.unavailable.code` when set, and is logged at WARN with class names only. Throw a `DomainException` whose code has `ErrorCategory.UNAVAILABLE` for other
  dependencies (an upstream API). Every 503 carries `Retry-After`
  (`persimmon.ddd.web.unavailable.retry-after`, 1s). A context that names a code under
  `persimmon.ddd.web.too-long.codes.<context>` answers a statement its own timeout cut (Spring's
  `QueryTimeoutException`, JDBC's `SQLTimeoutException`, or SQLState `57014`, PostgreSQL's and H2's
  cancelled statement) 504 `/problems/too-long` with that code and no `Retry-After`: the work ran
  past its bound, and a repeat would run it again. A lost connection or a full pool stays 503; a
  context that names no code keeps 503 for a cut statement too. A 503 means nothing was done: it is answered
  only while no outermost command of the request has committed (the first command the request's
  thread sends while no other runs; `RequestOutcome` records it). After one committed, any 5xx is 500
  `store.outcome-unknown` (a code has one status in every contract), as is a commit that failed once
  its handler returned, so it may or may not have landed. The transactions a `ManagesOwnTransactions`
  command's handler opens do not count (ADR-141): only that handler knows what a repeat would meet,
  so where one has committed and a 503 would mislead, it throws the exception below. A handler whose
  store fails after it made an effect outside the store throws `OutcomeUnknownException`
  (persimmon-ddd-application): it is answered 500 `store.outcome-unknown` whatever it wraps, a lost connection never making it a 503. A `ProblemCustomizer`
  bean adds properties or response headers to every problem detail, the ones Spring MVC writes and
  the ones persimmon filters write before MVC (idempotency answers carry `code`
  `idempotency.key-required`, `.key-too-long`, `.request-too-large`, `.in-progress`, `.result-unknown`, `.key-reused`, `.unavailable`).
- `X-Request-Id` is read or generated and echoed; it is on the MDC for the request.
- `persimmon-ddd-idempotency`: a client sends `Idempotency-Key` on an unsafe request (to one of
  `persimmon.ddd.idempotency.paths`, e.g. `/integration/**`, when listed; a route outside them
  ignores the key, is never claimed or replayed, and needs no key under `require-key`). The key is
  optional unless `require-key` makes it mandatory on every path in scope, or
  `persimmon.ddd.idempotency.require-key-paths` on the paths it lists, e.g. the money-creating
  `POST /bills/*/charges`; a listed path is in scope even when `paths` does not cover it. A request
  without a key there is 400 `idempotency.key-required`. The first
  call runs, a retry with the same body replays the stored response with
  `Idempotent-Replayed: true` (its own `X-Request-Id`; a problem body keeps the first call's
  `requestId`), a different request (method, path, query, content type, body, and any header
  named in `persimmon.ddd.idempotency.fingerprint-headers`) is 422, a concurrent duplicate is 409.
  A key is unique per tenant and principal, so another caller reusing a key runs its own request
  (and meets its own authorization) instead of getting the first caller's answer. The principal is
  the request's when the filter runs (`persimmon.ddd.idempotency.filter-order`, -90: after Spring
  Security's filter chain at -100). An app that authenticates in a filter of its own orders it
  before -90; one that authenticates later (a `HandlerInterceptor`) names its credential header in
  `key-scope-headers`. Headers named in `key-scope-headers` narrow it further,
  so the same key under another value of one (or absent instead of empty) is a separate call that
  runs. Then the `principal` column holds a SHA-256 of the principal and those headers instead of
  the principal; no migration, and the key keeps its 255 characters. Every listed header enters the
  hash, an absent one too, so declaring or changing the list re-keys every request it applies to,
  even one that never carries the new header: a retry of a call made before the change runs again.
  A route that needs headers of its own takes a `persimmon.ddd.idempotency.scopes` entry, so the
  change stays on that route:

  ```yaml
  persimmon.ddd.idempotency:
    key-scope-headers: X-Gateway-Caller,X-Gateway-Creator     # every path no entry names, as before
    scopes:
      - paths: /notices/**,/recipients/**                     # in scope even when paths does not cover them
        key-scope-headers: X-Acting-Creator                   # in place of the global list, not beside it
        fingerprint-headers: X-Channel
  ```

  The first entry whose paths match decides; a path no entry names keeps the global lists, hashed
  exactly as before, so adding an entry moves only its own paths' keys. An entry with the same list
  as the global one hashes the same, so a route can move into an entry without re-keying.
  Change a route's scope or fingerprint headers only when no retry can cross the deploy (one under
  the old list, its retry under the new, or old and new instances side by side in a rolling deploy):
  where the operation must never run twice (money, a call outside), drain its callers or wait out
  the TTL first, or give the change a new path. Pin the scope of one sample request per route in a
  test with `IdempotencyScopes.of(principal, scopeHeaders, headers)`: it is the filter's own
  computation, so a change that would re-key that route fails the test first.
  Completed responses expire after `persimmon.ddd.idempotency.ttl` (24h).
  A key's outcome commits with the operation it keys: the claim (`PENDING`) commits on its own, and
  the request's outermost command marks the key `TAKEN` in its own transaction, after its handler
  returns and before its commit, so the mark commits exactly when the command does. The answer is
  then kept under a `TAKEN` key, kept under a `PENDING` one for a 2xx (a write outside any command),
  and the key is freed for any other answer, whatever its status; after a commit that failed once
  its handler returned, the key stays `PENDING`. A command that manages its own transactions is
  refused under a key, as nothing would mark it. The key store must be in the database the unit of
  work's transaction manager commits to; the application does not start otherwise. Calls a command
  makes outside its transaction (another DataSource, a provider, a nested command's own
  transaction) must be idempotent by a key derived from the request's, or deferred past the commit
  through the outbox: the filter cannot see them, and a repeat after a rollback makes them again.
  A `ResponseRetention` bean decides keys by their answer on the `paths()` it names only, for
  handlers whose effect is outside any transaction (a relay to a provider); there nothing marks.
  A retention naming no path, or two whose paths overlap, stop the application from starting.
- `persimmon-ddd-openapi`: springdoc with the problem schema and default error responses on every
  operation; `/swagger-ui.html`.

### Idempotency recovery and upgrades

`lease` (default 1m) is how long a key without a kept answer reports `409 idempotency.in-progress`
with `Retry-After: 1`. After the lease, a `TAKEN` key reports `409 idempotency.result-unknown`
without `Retry-After` (its command committed: read its effect, never send it again under a new
key); a key still `PENDING`, whose command certainly did not commit, is freed and the repeat runs.
On a `ResponseRetention` path a key pending past its lease reports result-unknown, and neither a
retry nor cleanup removes it, even after 24h. The
original owner can still save its response after the lease. If execution throws, the filter
does not release the claim. If keeping the answer fails (`ResponseRetention` or `complete` throws),
the claim stays as it was (in-progress, then decided by its state past the lease) and the
client still gets the handler's answer, never a substitute 500. A claim that fails because the store is unreachable (the same rule as the web
module's 503) answers 503 with `Retry-After` before the handler runs, carrying the code the
handler's own 503 would (`persimmon.ddd.web.unavailable.codes.<context>`, else `.code`;
`idempotency.unavailable` when neither is set): to the client it is the service's outage, retried
later with the same key. `persimmon.ddd.idempotency.unavailable-code` names another code for an API
whose contract already publishes one, on the paths under `unavailable-code-paths` (every path when
none are listed), e.g. `unavailable-code=idempotency.unavailable` with `unavailable-code-paths=/api2/**`.
Any other claim failure escapes as before.

0.1.4 changed that 503's default code from `idempotency.unavailable` to the handler's: an app that
sets a web unavailable code and publishes `idempotency.unavailable` sets `unavailable-code` back,
on that API's paths only.

0.1.3 moved the filter from `HIGHEST_PRECEDENCE + 40` to -90, after Spring Security. With Spring
Security, keys stored before the upgrade were scoped to an empty principal, so a retry of such a
call under its principal runs again; drain keyed traffic across the upgrade, or set
`filter-order` back to -2147483608 until the old keys expire (`ttl`).

The filter mints each claim's token, so a claim that threw (its row may have landed after all)
and a release that failed are queued and retried every `persimmon.ddd.idempotency.release-delay`
(1s) until the store answers; the request was never handed on, and a release that matches no
pending row with that token deletes nothing. The queue is in memory: a release still queued when
the process stops is lost, and that key stays `PENDING` until its lease ends, then is decided as
above (freed and run, or result-unknown on a `ResponseRetention` path). `IdempotencyStore.claim` takes the
token as its fourth argument; a custom store stores it.

Idempotency logs use the existing request-id/trace context:

- `idempotency_decision`: replay or refusal with its problem code and selected response status;
  a failed claim is marked `stage=claim`. These requests do not enter business execution.
- `idempotency_record`: completion acknowledged by the store (`saved`), ownership check failure
  (`not_owned`), or release's actual affected rows (`released` / `not_matched`). The MyBatis store
  reports release counts; a custom store must report its own result because `abandon` returns void.
  Errors identify `retention`, `complete`, or `release`; an operation error does not prove that
  the database was unchanged; a failed release is queued, and a failed retry of it is logged with
  `stage=retry` and the queue's size.
- `idempotency_response_write`: failures while copying an executed response, replaying a stored
  response, or writing a problem. `response_status` is the selected status, not proof of receipt.

Expected decisions/results are INFO, ownership/release errors WARN, and other failures ERROR.
Failure logs contain exception types, not messages, causes or stacks that may expose credentials.
No raw key, claim token, URL, query, request/response body, or credential header is logged.
Logging does not add a flush, change exception propagation, or change retention/retry behavior.

For a crashed request, reconcile with the system that performed the side effect. Record the
recovered response, or release the claim only after proving the operation was not performed and
the original execution can no longer send. Use the row's claim token when completing or releasing
it. There is no automatic reconciliation endpoint; this is an operator or application recovery
step. Do not delete unknown claims, switch keys, or extend the lease as a substitute for checking
the external result. A `ResponseRetention` for a relay must keep every answer whose effect is
unknown on the paths it names.

The ownership fix adds nullable `claim_token` in migration V2 for H2, PostgreSQL and MySQL;
V1 is unchanged. Apply V2 before running the new code (the Flyway module does this at startup).
Existing completed responses still replay, and existing pending rows without a token stay
blocked when their lease expires; reconcile those legacy rows separately. Custom
`IdempotencyStore` implementations and direct callers must carry `Claim.Won.token()` into
`complete` and `abandon`; completion must fail if the token no longer owns a pending row.

0.2 adds the `TAKEN` state, written in the outermost command's transaction (`markTaken`); the
`state` column already fits it, so there is no migration. `ResponseRetention` gains `paths()` and
no longer has an application-wide default: declare one only for the paths it decides.
`IdempotencyStore` implementations add `markTaken` and the five-argument `claim`.

Drain and stop every old instance, including its purge scheduler, before enabling new writers.
Old instances do not check tokens and can still delete or overwrite new rows; mixed-version
traffic is unsafe. For rollback, stop new writers first and leave the additive column in place;
old code can read it but reinstates the original races and unsafe lease recovery, so keep keyed
traffic stopped until the fixed version is restored. Do not drop the column or erase pending
rows as part of rollback.

### Effects outside the store

A key settles with what committed, so the filter sees only the database the unit of work commits
to. Anything else a handler does under a key is outside the store: a call to another service, a
provider or SMTP, a write through another DataSource, a nested command's own transaction (one that
opens `REQUIRES_NEW`). A repeat after the command rolled back makes it again. Make each one safe
where it is made:

1. **Keyed from the request's key.** Pass the callee an idempotency key derived from the request's
   (the request key plus the operation, hashed), so a repeat is the same call to it: the same
   request's key always derives the same key, the callee keeps it (Stripe keeps one at least 24
   hours) and refuses it with other parameters. Billing's call to Payment, Payment's to Stripe.
2. **After the commit, through the outbox.** Publish an integration event or schedule a command in
   the command's transaction; the call is made once it committed, at least once, never on a
   rollback. For a call whose result the answer does not need.
3. **Only for an effect that does no harm made twice** (an SMS whose first code is void): call
   synchronously, and when the store then fails, throw `OutcomeUnknownException(message, cause)`.
   It is answered 500 `store.outcome-unknown` whatever it wraps, so no client sends the request
   again on its own. The key is still freed (nothing committed), so a deliberate resend under the
   same key repeats the call, which such an effect allows.

Never 3 for money or anything else that must not happen twice: 1 must hold, or the call goes
through the outbox.

The rest of the rules for a keyed endpoint:

- Write through one command sent on the CommandBus. A write in the controller through
  `@Transactional` or a `JdbcTemplate` marks no key and counts as no commit: a 2xx keeps the key,
  any other answer frees it, and a lost connection after it is still answered 503.
- A `ManagesOwnTransactions` command is refused under a key (500): nothing would mark it.
- A timeout or a missing answer from a callee is an unknown outcome, not "nothing done": treat it
  as in 3, never as a 503. A persimmon-ddd callee's 503 does mean nothing was done there.
- A `ResponseRetention` is for a relay whose effect is outside any transaction. It names its
  `paths()`; on them the answer decides the key, elsewhere it has no say.

### Calling services (persimmon-ddd-calling-services)

Add the module to a service other services call. It is on once present: no flag turns it off, so
no setting left out opens a context. Every context is guarded unless listed as unguarded.

```yaml
persimmon.ddd.calling-services:
  services:
    legacy-backend:
      credential: ${RELAY_CREDENTIAL}   # unset or blank matches no call
      contexts: ["*"]                   # every guarded context; written out, never the default
    some-sender:
      credential: ${SOME_SENDER_CREDENTIAL}
      contexts: [notification]          # context names as ContextNames gives them (package segments)
  unguarded-contexts: [platformintegration]
  exempt-paths: [/provider-notices, /actuator/health/**]   # paths with an authentication of their own
  acting-headers: [X-Acting-Creator, X-Acting-Ops-User]
```

One filter, before idempotency, on every call mapped to a handler of a guarded context (actuator's
included; the context is the handler's, never the path's): the bearer credential is compared with
every service's in constant time. None matches: 401 `calling-service.unauthenticated` with
`WWW-Authenticate: Bearer`. The service may not call the handler's context: 403
`calling-service.not-permitted`. A call no handler maps (Spring's static resource handler
included) is answered as before; the error dispatch is never filtered. Two services sharing one
credential stop the start.

A controller takes a `CallingService` parameter, or code that has the request calls
`CallingService.of(request)`: the service's `name()` and `acting(header)`, empty for an absent or
blank acting header. With no service bound (an unguarded context, an exempt path) both answer 401.
What a service may do inside a context stays that context's rule. The calling service is also the
request's principal (`getUserPrincipal()`), so persimmon-ddd-idempotency scopes a key by the service
that sent it: two services sending one key are two claims. Adding the module re-keys every keyed
call from another service, so a retry of a call made before the change runs again.

### Calling a persimmon-ddd service (persimmon-ddd-client)

`persimmon-ddd-client` is for the calling side, a Spring Boot 4 / Java 17 service with `httpclient5`
on its classpath; it has no parent and ships nothing to the caller (every dependency provided). A
context's client is the context's own class over one `ContextClient`, with an auto-configuration of
a few lines and no properties class. It is the one layer that retries (ADR-139): the calling service
does not wrap it in another retry.

```java
@AutoConfiguration(afterName = "org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration")
@ConditionalOnProperty("acme.sales-credit.client.base-url")
public class SalesCreditClientAutoConfiguration {
  @Bean @ConditionalOnMissingBean
  SalesCreditClient salesCreditClient(Environment environment, RestClient.Builder builder,
      HttpClientSettings settings, ObjectProvider<SslBundles> bundles, ObjectProvider<MeterRegistry> registry) {
    return new SalesCreditClient(ContextClient.bind(environment, "acme.sales-credit.client", builder, settings,
        bundles.getIfAvailable(), registry.getIfAvailable(),
        ClientDefaults.none().withReadTimeout(Duration.ofSeconds(75)).withDeadline(Duration.ofSeconds(80)),
        SalesCreditRefusedException::new, SalesCreditUnavailableException::new));
  }
}
```

The context client implements `AutoCloseable` and closes its `ContextClient`, so the bean closes the
pool. `bind` reads `<prefix>.base-url` and `<prefix>.credential` (or, where the prefix names
neither, the pair under `ClientDefaults.sharedPrefix`); a missing one stops the start. The client
keeps the caller's `RestClient.Builder` for its interceptors, observation and converters, sends
`Authorization: Bearer <credential>`, and replaces the request factory with an Apache HttpClient
and pool of its own, Apache's automatic retries off: TLS from `<prefix>.ssl-bundle`, else the bundle
`spring.http.clients` names, else the JVM's; the JVM's proxy properties honored; the pool's use
published under the prefix's name where a `MeterRegistry` is given.

| Setting | Core default | |
|---|---|---|
| `connect-timeout` / `read-timeout` | 2s / 5s | per attempt, cut to what remains of the deadline |
| `deadline` | 15s | no attempt starts past it; a call may outlast it by one attempt |
| `max-attempts` | 3 | |
| `initial-backoff` / `max-backoff` | 100ms / 2s | wait before attempt n+1: random up to min(max, initial × 2ⁿ⁻¹), or the Retry-After sent |
| `connection-acquire-timeout` | 2s | a wait for a pooled connection past it is not retried |
| `max-connections` / `idle-timeout` / `connection-ttl` | 50 / 30s / 5m | the pool's, never per call |

Each value comes from the core's default, replaced by `<sharedPrefix>.*`, the context client's
`ClientDefaults`, `<prefix>.*`, and, for the first seven, `client.with(CallOptions...)`, a copy over
the same pool. A value out of range (max-attempts below 1, a duration or max-connections not above
zero, initial-backoff above max-backoff) stops the start, or is refused by `with`.

A call is `client.call(operation, method, path, uriVariables...)`, then `acting(header, value)`,
`query(name, value)` (a null or blank value sends nothing; values are encoded as URI variables),
`body(...)`, `read()` for a POST that changes nothing, `keyed()` for a write whose service keys it
(persimmon-ddd-idempotency covers its path), `idempotencyKey(key)` for the call's own key, and
`answer(Type.class)` or `send()`. Every write sends an `Idempotency-Key`, the same on each attempt.

- An attempt that never reached the service (refused, unknown host, connect timeout, TLS handshake)
  is retried for any call.
- A read (GET, or `read()`) is also retried when sent with no answer and on 408, 500, 502, 503.
- A `keyed()` write is also retried when sent with no answer and on 502, 503 and 409
  `idempotency.in-progress`, never on 500. An unmarked write is never retried once sent.
- Nothing else: not 429 (a context's refusal; its `Retry-After` is the caller's), not 504, not a
  full pool. A retry is made only when the deadline still holds its wait and a full read timeout.

After the last attempt a 2xx is the answer; any 4xx but 409 `idempotency.in-progress` and
`.result-unknown` is the context's `RefusedException`, anything else its `UnavailableException`
(status 0 for no answer). Both keep `status()`, `code()`, `detail()`, `errors()`, every member in
`problem()`, `retryAfter()`, `attempts()` and, for a write, `outcomeUnknown()`: an attempt was sent
with no answer, or answered a 5xx other than 503, or 409 `idempotency.in-progress` or
`.result-unknown`. Its reading is tested against problem details recorded from persimmon-ddd-web
itself.

### What each answer tells a caller

| Answer | Meaning | What the caller does |
|---|---|---|
| 2xx; `Idempotent-Replayed: true` on a repeat | done (once) | use it |
| 4xx with a code | refused, nothing done | fix the request; a repeat is refused the same way |
| 401 `calling-service.unauthenticated` / 403 `calling-service.not-permitted` | the credential, or this service in this context | configuration, never retried |
| 409 `idempotency.in-progress` (`Retry-After`) | the first call under the key still runs | same key, after `Retry-After` |
| 409 `idempotency.result-unknown` | the first call committed and its answer was not kept (on a relay's path: its outcome is unknown) | read the outcome; never send it again under a new key |
| 422 `idempotency.key-reused` | another request under this key | a new key for a new request |
| 503 (any code, `Retry-After`) | nothing was done | same key, after `Retry-After` |
| 502 / 504 / no answer | unknown | same key; never a new one, which could do it twice |
| 500 `store.outcome-unknown` | may or may not have been done | read the outcome first; never resent on its own |
| 500 without a code | a fault before anything committed | report; no automatic retry |

A key lives `persimmon.ddd.idempotency.ttl` (24h); a call still unsettled after that is reconciled
by reading, not by resending.

## 7. Between contexts

**Events.** A context publishes a record from its `-api` module:

```java
@EventType(context = "ordering", name = "OrderConfirmed", version = 1)
public record OrderConfirmedEvent(String orderId, String customerId) implements IntegrationEvent {
  public String subject() { return orderId; }   // rows with one subject are delivered in order
}
```

`IntegrationEvents.publish(event, context)` writes an outbox row in the command's transaction
(wire type `ordering.OrderConfirmed`, source `ordering`). The relay polls the table, leases
rows, and delivers each on a worker thread of its own. A consumer is an `@EventListener` on `EventEnvelope<OrderConfirmedEvent>` in
the consuming context's `-adapter` module; the envelope carries event id, source, tenant,
correlation and causation ids. Delivery is at least once: make listeners idempotent or let the
inbox do it (below).

**In one process** the dispatcher groups the event's listeners by bounded context and runs each
context in its own transaction with its own inbox record (`persimmon_inbox`, keyed by context,
source and event id). Every context gets every attempt, so a failing listener in billing never
keeps the event from inventory, even when billing fails for good. Billing is retried alone, with
backoff, up to `max-attempts`, then dead-lettered; inventory's listener, which succeeded, is
neither rolled back nor run again, and a replay of the dead letter runs only billing. While any
context's failure is retryable the row is retried (a context that fails for good runs again with
it, rolled back each time); the dead letter's `last_error` names the failing contexts. A context
that loses an optimistic lock (`ConcurrencyConflictException`) runs again at once in a fresh
transaction, inbox check included, up to `persimmon.ddd.command.conflict-retries` (3) times, before
the row backs off; the command chain's own retry never applies there, since the relay's
transaction is already open. A `ManagesOwnTransactions` command is not retried this way. The
monolith fails the way the split services will.

**Across processes** nothing in the code changes. Route the event types to a destination:

```yaml
persimmon.ddd.outbox.routes:
  "ordering.*": ordering.events        # exact type or a prefix ending in *
```

and add `persimmon-ddd-kafka` to both deployables; the producer side sends routed rows as
CloudEvents-style records keyed by subject, the consumer side lists
`persimmon.ddd.kafka.consumer.topics` and hands records to the same dispatcher, same listeners,
same inbox. Permanent failures (unknown type, unreadable payload) go to `<topic>.DLT`.

With RabbitMQ instead, add `persimmon-ddd-rabbit`: the destination is a topic exchange, the
routing key is the event type, and the consumer side binds its queue by pattern. The producer side
turns publisher confirms on; without them a message the broker refuses or loses is marked sent:

```yaml
spring.rabbitmq.publisher-confirm-type: correlated   # producer: the relay waits for the broker's confirm
persimmon.ddd.rabbit.consumer:
  enabled: true
  bindings:
    ordering.events: "ordering.*"      # exchange -> routing-key pattern; the queue is the app name
```

Rejected messages land in `<queue>.dlq`.

**Evolving an event.** Bump `version` and add an `EventUpcaster<OldEvent, NewEvent>` bean on the
consumer; old rows and old records are moved forward before delivery. The other way round cannot be:
during a rollout an old instance also claims rows of the types and versions only the new one has. It
puts such a row back, no attempt counted, for a new instance to take, and dead-letters it only
`persimmon.ddd.outbox.unknown-type-wait` (15m) after it fell due. Set that longer than a rollout
takes; later rows of the subject wait behind it.

**Synchronous calls.** When a context needs an answer now, the provider publishes an interface
and record DTOs in its `-api` module and implements them as a bean; the consumer injects the
interface. The day the provider is a service, the consumer swaps the bean for an HTTP client of
the same interface. ArchUnit allows nothing but interfaces, records and enums in `..api..`, so
the provider's internals cannot leak into the contract.

## 8. Later, and sagas

`CommandScheduler.schedule(command, at, context)` sends a command later, durably: the row commits
with the caller's transaction and the outbox relay sends it when due, under the same tenant,
correlation and trace, with the same retries and dead letters. Give a scheduled command a stable
wire name so a rename does not strand rows already scheduled:

```java
@CommandType("ordering.CancelUnconfirmedOrder")
public record CancelUnconfirmedOrder(@NotBlank String orderId) implements Command<Void> {}
```

`schedule(command, at, context, subject)` also queues it with a subject: pass the id of the aggregate
the command changes, the subject that aggregate's integration events carry. The command joins
that subject's queue when it falls due: it runs after every row of the subject written before
then, and no later row of the subject runs beside it, in this instance or another. A command due
in a month holds nothing back until then. The queue follows the order rows are written in, so the
transactions writing one subject's rows must not overlap; they don't when each changes that
aggregate, whose version makes them one after another. Without a subject a scheduled command is
ordered against nothing, not even another command for the same aggregate.

A handler that waits on something slow outside the database (a payment provider, up to tens of
seconds) must not hold a connection while it waits. Mark its command `ManagesOwnTransactions`:

```java
public record CapturePayment(String paymentId) implements Command<Void>, ManagesOwnTransactions {}
```

Its handler runs with no unit of work around it, so no transaction is begun and no connection is
taken for it. The handler opens short transactions of its own (a `TransactionTemplate`, e.g. one
to record before the call and one after), and inside them everything works as in any command's
transaction: repository saves, domain events published on save, `IntegrationEvents.publish`,
`CommandScheduler.schedule`. A `ConcurrencyConflictException` is not retried by running the
handler again (that would repeat the outside call); retry inside the handler's own transaction if
it should be. When the store fails after one of these transactions committed, the request is still
answered 503, "nothing was done", unless the handler throws `OutcomeUnknownException` (section 6).
Sent from inside another handler's transaction, the command joins that transaction, and the caller's
connection stays held; send it from outside one. Scheduled, it holds no transaction either: the
inbox is read before the handler and recorded after it returns, each in a short transaction, so a
crash in between runs the handler again, which must be idempotent.

A saga is event handlers plus a deadline. The scaffold's `OrderPlacedHandler` schedules
`CancelUnconfirmedOrder` for `ordering.confirmation-timeout` later; its handler checks the order is
still `PLACED` before cancelling, so a confirmed order ignores it. Every reply from another context
is an integration event whose listener sends the next command. There is no saga table and no
cancel: the handler decides whether the command still applies when it arrives.

## 9. Tenancy

Off by default; every row is tenant `__root__`. To turn it on:

```yaml
persimmon.ddd.tenancy:
  enabled: true
  tables: [orders, order_line]      # scoped by tenant_id in SQL; every other table must be listed in exempt-tables
  trust-header: true                # only behind a gateway that owns X-Tenant-Id; else declare a TenantResolver bean
```

`exclude-paths` (default `/actuator/**`) lists paths served without a tenant, in Spring MVC's
pattern syntax (`PathPatternParser`, as `persimmon.ddd.idempotency.paths`): `**` only as the last
segment, so a pattern such as `/api/**/health` stops the start. A path with `;`, `..` or an encoded
separator is never excluded.

`TenantContext.effective()` is the request's tenant; outbox rows carry it and listeners run under
it; `TenantContextTaskDecorator` carries it across `@Async`. The guard refuses a table nobody
decided about, so a new table is a decision, not an accident.

## 10. Operating it

Properties, with defaults:

| property | default | meaning |
|---|---|---|
| `persimmon.ddd.outbox.workers` | 1 | the relay's own threads, one row each; a slow row holds only its own. Above 1, rows of different subjects run at once: check the list under Throughput first |
| `persimmon.ddd.outbox.batch-size` | 100 | most rows one claim leases; `OutboxRelay.relay()` leases this many and delivers them on the caller's thread |
| `persimmon.ddd.outbox.poll-delay` | 1s | pause between polls when the last one found nothing |
| `persimmon.ddd.outbox.lease` | 5m | wall-clock time a claimed row stays with its instance without renewal: how long the rows of an instance that died wait before another takes them over. The relay renews it every lease/3 while the row is being delivered, so a slow row is never taken over while it runs |
| `persimmon.ddd.outbox.stuck-after` | 5m | a delivery running longer is logged at WARN and counted in `persimmon.outbox.stuck`, once |
| `persimmon.ddd.outbox.shutdown-timeout` | 30s | how long stopping waits for running rows; keep it under the pod's termination grace period, minus the rest of shutdown |
| `persimmon.ddd.outbox.max-attempts` | 10 | transient failures before dead-lettering |
| `persimmon.ddd.outbox.unknown-type-wait` | 15m | how long after it fell due a row this instance has no class for is left to an instance that has one, before it is dead-lettered; longer than a rollout takes, old instances included |
| `persimmon.ddd.outbox.retry.base-backoff` / `max-backoff` | 1s / 1m | exponential with jitter |
| `persimmon.ddd.outbox.cleanup.enabled` | false | purge sent rows and old inbox records |
| `persimmon.ddd.outbox.cleanup.retention` / `inbox-retention` | 7d / 30d | inbox retention must exceed the broker's; a dead letter's inbox records stay until it is replayed or discarded |
| `persimmon.ddd.outbox.routes` | {} | type or prefix → destination |
| `persimmon.ddd.outbox.relay-enabled` | true | false in tests that call `OutboxRelay.relay()` themselves |
| `persimmon.ddd.command.conflict-retries` | 3 | optimistic-lock retries |
| `persimmon.ddd.kafka.consumer.enabled` / `topics` / `group-id` | false / [] / app name | the inbound bridge |
| `persimmon.ddd.rabbit.consumer.enabled` / `bindings` / `queue` | false / {} / app name | the inbound bridge, exchange → pattern |
| `persimmon.ddd.idempotency.ttl` / `lease` / `max-body-size` | 24h / 1m / 1MB | response retention / wait before reporting unknown (no automatic reclaim) / body limit |
| `persimmon.ddd.idempotency.replayed-headers` | [] | response headers a replay carries besides `Content-Type`, `Location`, `ETag`, `Content-Language` |
| `persimmon.ddd.idempotency.fingerprint-headers` | [] | request headers that are part of "the same request" (e.g. one that names who the call is for); another value, or absent instead of empty, under the same key is 422 |
| `persimmon.ddd.idempotency.key-scope-headers` | [] | request headers that scope the key next to tenant and principal (e.g. caller and the party the call is for); another value, or absent instead of empty, is another key that runs |
| `persimmon.ddd.idempotency.scopes` | [] | entries of `paths`, `key-scope-headers`, `fingerprint-headers`: the first whose paths match uses its own lists in place of the global ones; its paths are in scope; an entry without paths refuses to start |
| `persimmon.ddd.idempotency.paths` | [] | path patterns the filter applies to (Spring MVC syntax, without the context path); none listed, every path |
| `persimmon.ddd.idempotency.require-key-paths` | [] | path patterns, same syntax, where an unsafe request without a key is 400 `idempotency.key-required` even with `require-key` off; each is in scope even outside `paths` |
| `persimmon.ddd.idempotency.unavailable-code` | blank | code of the 503 for a claim the store cannot take, on `unavailable-code-paths`; blank, or elsewhere, the web module's code for the request's context (`idempotency.unavailable` when none) |
| `persimmon.ddd.idempotency.unavailable-code-paths` | [] | path patterns, same syntax, where `unavailable-code` applies; none listed, every path |
| `persimmon.ddd.idempotency.filter-order` | -90 | the filter's order; authentication must run before it for the key to be scoped by the principal |
| `persimmon.ddd.web.unavailable.code` / `codes.<context>` | none / {} | `code` of a 503 for an unavailable dependency, per bounded context or for all |
| `persimmon.ddd.tenancy.*` | off | section 9 |
| `persimmon.ddd.flyway.enabled` | true | |

Metrics (Micrometer, when a `MeterRegistry` exists): `persimmon.outbox.pending`,
`persimmon.outbox.lag.seconds` (how long the oldest unsent row has waited; a scheduled command
counts from when it fell due), `persimmon.outbox.dead_letters`, `persimmon.outbox.dispatch` (timer
by type), `persimmon.outbox.retried`, `persimmon.outbox.dead_lettered` (by type and reason),
`persimmon.outbox.stuck` (by type: deliveries running past `stuck-after`). Alert on lag, dead
letters and any stuck delivery.

Dead letters: `GET /actuator/outbox` lists them (newest first, with the last error),
`POST /actuator/outbox/{eventId}` replays one, `DELETE` discards it. Expose it with
`management.endpoints.web.exposure.include` and protect `/actuator` like any admin surface.

Throughput: per instance, one claimer thread leases as many rows as there are idle workers
(`workers`, 1) and hands each to one, on threads of the relay's own, never the application's
`@Scheduled` thread. Rows of one subject stay in order: none is leased while an older one of its
subject is unsent, so two never run at once. Several instances lease disjoint rows the same way.
What the relay reads per row does not grow with the number of rows due, thanks to the index 0.2.3
adds (`V2__persimmon_outbox_pending.sql`); rows in backoff at the head of the queue are read past.
On PostgreSQL, writes to `persimmon_outbox` wait while that migration scans the table: 0.2 s for 2
million rows in memory, longer from disk. Where that is too long, create the index first with
`CREATE INDEX CONCURRENTLY`, under the same name.

Leases run on the wall clock, never on the application's `Clock` bean, so a test clock moved
forward frees no row that is still being delivered. While a row is delivered its lease is renewed,
and only the holder of the lease may mark the row sent, retry it or dead-letter it; a worker that
lost its lease (a database outage longer than the lease) changes nothing and logs a warning. So a
row runs twice at once only when its instance stopped renewing: it died, or could not reach the
database for a whole lease.

A delivery that never returns keeps its row, and with it its subject, until its instance stops.
Give every outside call a handler makes (HTTP, SMTP, a payment provider) a timeout shorter than
`stuck-after`, so a hang becomes a failure that is retried and dead-lettered. If
`persimmon.outbox.stuck` fires anyway, restart the instance the log names; its rows are taken
over once their lease runs out.

Order has limits. A scheduled command without a subject is ordered against nothing, not even
another command for the same aggregate; give it one (section 8). A dead letter that is replayed goes back in as a new row
written now, so it runs after rows of its subject written since: order per subject does not
survive a replay. A row in backoff holds back only later rows of its own subject.

With one worker a slow listener or scheduled command holds every later row of the instance. More
workers let a slow row hold only its own, but rows of different subjects then run at once and
nothing orders them against each other. `workers` counts threads per instance: two instances are
two relays delivering at once even with `workers: 1`, and a rolling deploy runs two for a while
(old and new pods). So check each listener and scheduled-command handler before raising `workers`,
and before running more than one instance:

- Does it change a row that another subject's event also changes? Then it needs a version column
  or an atomic update (`SET n = n + ?`); a read-modify-write of the whole row loses updates silently.
- Does it check, then insert? A unique constraint must back it, or two threads both insert.
- Does it assume another subject's event, or a scheduled command, was handled first (a row it
  reads, a default when the row is missing)? That held by luck with one worker; with more it fails
  silently.
- Does its bean keep mutable state (a `HashMap`, a counter, `SimpleDateFormat`)?
- Do external rate limits and the connection pool (one connection per busy worker, plus web
  traffic) allow the extra parallel calls?

A listener that does slow work can also hand it off and return. On shutdown the claimer stops and
running rows get `shutdown-timeout` (30s) to finish; one still running is delivered again once its
lease, no longer renewed, runs out.

Failure semantics in one line: at least once, in order per subject (scheduled commands without a
subject and replayed dead letters aside), deduplicated per context by the inbox, a lost optimistic lock
retried at once, then retried with backoff, dead-lettered with the last error, traced as a child span of the
request that wrote the row.

## 11. Testing

- Unit: aggregates and handlers are plain Java; `SimpleCommandBus` with a `List::add` lambda
  for `IntegrationEvents` is the whole harness.
- Slice: `@SpringBootTest` on H2 with `persimmon.ddd.outbox.relay-enabled=false` and
  `relay.relay()` called where the test wants delivery (`OrderingFlowTest`).
- Architecture: `ArchitectureTest` with `PersimmonDddRules.all()` and
  `boundedContextsShouldDependOnEachOtherOnlyThroughApi("<base package>")`.
- Real database: a Testcontainers `@Container @ServiceConnection` field; the framework's own
  suites run on PostgreSQL and MySQL this way.
- Source rules: PMD, by `persimmon-ddd-pmd` (below).

### PMD (persimmon-ddd-pmd)

ArchUnit checks what bytecode shows: who depends on whom, what is called, what is annotated.
`persimmon-ddd-pmd` checks what only the source shows, as PMD rulesets on maven-pmd-plugin's
classpath. A rule that can be said as a dependency, a call or an annotation belongs in
`PersimmonDddRules`, never in both.

- `persimmon/pmd/conventions.xml`, persimmon-ddd's own:
  `ValueObjectCopiesItsCollections` (a non-private record in a `.domain` or `.api` package copies each
  collection component), `CommandHandlerCatchesAStoreFailureAndGoesOn` (a command handler that
  catches `Exception`, `DataAccessException` and the like without throwing: its unit of work would
  commit, and on PostgreSQL every later write fails), `CommandHandlerCatchesAConflict` (the bus
  retries a conflict only when it reaches it), `EventListenerSwallowsAFailure` (the outbox would
  count the event delivered), `ErrorCodeFollowsTheContextKebabForm`, `ControllerAnswersAFailureByHand`
  (throw a `DomainException`; the web layer writes the problem detail).
- `persimmon/pmd/defects.xml`: PMD's own rules that find a defect, or code worth fixing, in any
  Java service: lost or hidden failures, null and equality slips, a `default` in a switch over every
  constant of an enum (a new status must be a compile-time decision), dead code, needless imports and
  qualified names, a class that should be `final`, braces on every `if`, `else`, `for`, `while` and
  `do`. Rules about taste are left out.
- `persimmon/pmd/persimmon-ddd.xml`: both.

The scaffold runs `maven-pmd-plugin`'s `check` in `mvn verify` over every module's main code, with
`persimmon-ddd-pmd` as the plugin's dependency, and fails on priority 1-3 (`pmd.failurePriority`).
Its rules are the project's own `config/pmd/ruleset.xml` (`.mvn/` marks the root it is read from),
which references persimmon's; change them there, never in a copy:

```xml
<rule ref="persimmon/pmd/persimmon-ddd.xml">
  <exclude name="LooseCoupling"/>                       <!-- drop one -->
  <exclude name="ValueObjectCopiesItsCollections"/>
</rule>
<rule ref="persimmon/pmd/conventions.xml/ValueObjectCopiesItsCollections">
  <priority>4</priority>                                <!-- report, do not fail -->
  <properties>
    <property name="packagePattern" value="\.(domain|api|model)(\.|$)"/>
  </properties>
</rule>
<!-- and any rule of PMD's (category/java/...) or of the service's own, XPath or Java -->
```

Every name a convention rule matches is a property (`handlerTypes`, `caughtTypes`,
`conflictTypes`, `listenerAnnotations`, `errorCodeTypes`, `codePattern`, `controllerAnnotations`,
`failureStatuses`, `packagePattern`, `collectionTypes`). One deliberate case takes
`@SuppressWarnings("PMD.RuleName")` with a comment saying why it is safe, such as a handler catching
a read on another DataSource. An existing service adds the plugin block, the `<pluginRepositories>`
block (Maven looks a plugin's dependencies up only there) and the ruleset file from the scaffold;
one with many findings may start with maven-pmd-plugin's `excludeFromFailureFile` as
a baseline and fail on new findings only. The rules are tested on the PMD that maven-pmd-plugin
3.28.0 runs (7.17.0), and on 7.30.

## 12. Before production

- Swap H2 for the driver plus `flyway-database-postgresql` or `flyway-mysql`; point
  `spring.datasource` at it.
- Turn on `cleanup`; set `inbox-retention` above the broker's retention.
- Expose `/actuator/outbox` and the metrics; alert on `persimmon.outbox.lag.seconds` and
  `persimmon.outbox.dead_letters`.
- Tenancy `trust-header: true` only behind a gateway that sets the header itself; otherwise a
  `TenantResolver` bean that reads the token.
- Authentication and authorization are not in these modules: Spring Security as usual.
- Pin a released version (`v*` tag) rather than a `-SNAPSHOT`.

## 13. Known limits

- A scheduled command without `@CommandType` is stored under its class name; a rename strands
  pending rows, dead-lettered `unknown-type-wait` after they fall due (replay after restoring the
  name).
- A listener declared with `@EventListener(id = "...")` cannot be traced to its class; it is
  recorded under the deployable's name, not a context's.
- A listener registered after the context started (lazy beans) takes part from the next delivery
  on; the listener set is looked up per delivery.
- `CommandScheduler` has no cancel; the queue holds a row per deadline until it fires.
- Relay dispatch is sequential per instance.
