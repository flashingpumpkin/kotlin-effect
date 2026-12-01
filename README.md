# kotlin-effect

Typed, composable effects for Kotlin on the JVM, in the manner of Effect TS, ZIO and Cats Effect. Nothing suspends. A fiber is a thread, virtual by default, so the library works under Spring MVC, JDBC and any other blocking stack.

```kotlin
class RefundOrder(private val orders: Orders, private val payments: Payments) {
    fun handle(id: OrderId): Effect<Order.Refunded, CheckoutError> = effect {
        val order = orders.find(id).bind()
        val paid = Effect.fromResult(order.refundable()).bind()
        val refund = payments.refund(paid.id, paid.charge).bind()
        orders.save(paid.refunded(refund)).bind()
    }
}

val result: Result<Order.Refunded, CheckoutError> = runtime.runSync(refundOrder.handle(id))
```

The guide and the API reference are at [flashingpumpkin.github.io/kotlin-effect](https://flashingpumpkin.github.io/kotlin-effect/).

## Status

Group `io.effectivelabs`, package `io.effectivelabs.effect`. The modules `effect-core`, `effect-test`, `effect-spring`, `effect-exposed` and `effect-jedis` are published to GitHub Packages. Consumers need JDK 21 and Kotlin 2.4 or later, because the API uses context parameters.

```kotlin
repositories {
    mavenCentral()
    maven {
        url = uri("https://maven.pkg.github.com/flashingpumpkin/kotlin-effect")
        credentials {
            username = providers.gradleProperty("gpr.user").orNull
            password = providers.gradleProperty("gpr.key").orNull
        }
    }
}

dependencies {
    implementation("io.effectivelabs:effect-core:0.1.0-SNAPSHOT")
    testImplementation("io.effectivelabs:effect-test:0.1.0-SNAPSHOT")
}
```

GitHub Packages asks for credentials even to read a public package. Put a GitHub user name in `gpr.user` and a personal access token with the `read:packages` scope in `gpr.key`, in `~/.gradle/gradle.properties`. The published versions are listed under [Packages](https://github.com/flashingpumpkin?tab=packages&repo_name=kotlin-effect) on GitHub.

## The idea

An `Effect<A, E>` describes a computation that succeeds with an `A` or fails with a typed error `E`. Building one runs nothing. An `EffectRuntime` runs it at the edge of the program and returns a result4k `Result<A, E>`.

Errors come in two kinds. A typed error is part of the signature and the caller must deal with it. A defect is a bug or an unexpected throw. It bypasses typed recovery and surfaces as a `FiberFailure` from `runSync`.

There is no `R` type parameter and no layer system. Dependencies arrive by constructor from Spring or any other container.

## Building effects

```kotlin
Effect.success(42)                                  // Effect<Int, Nothing>
Effect.fail(CheckoutError.ProviderTimedOut)         // Effect<Nothing, CheckoutError.ProviderTimedOut>
Effect.die(IllegalStateException("bug"))            // a defect
Effect.sync { cache.size }                          // a throw here is a defect
Effect.attempt { jdbc.query(sql) }                  // Effect<Rows, Throwable>
Effect.attempt(::toDbError) { jdbc.query(sql) }     // a throw becomes a typed error
Effect.future { httpClient.sendAsync(request) }     // from a CompletionStage
Effect.fromResult(order.refundable())               // from a result4k Result
Effect.sleep(250.milliseconds)
```

## Direct style

`effect { }` builds an effect from ordinary Kotlin. `bind()` runs another effect and returns its value. If that effect fails, the block ends there and the failure becomes the block's failure.

```kotlin
fun handle(command: PlaceOrderCommand): Effect<Order.Paid, CheckoutError> = effect {
    val customer = customers.find(command.customer).bind()
    val charge = payments.charge(command.order, customer.id, command.total).bind()
    orders.save(Order.Paid(command.order, customer.id, charge)).bind()
}
```

`bind()` exists only inside an `effect` block. A helper that binds declares the capability it needs.

```kotlin
context(_: Binder<CheckoutError>)
private fun paidOrder(id: OrderId): Order.Paid {
    val order = orders.find(id).bind()
    return Effect.fromResult(order.refundable()).bind()
}
```

Three rules. An effect that is never bound never runs. Do not catch `Throwable` around a `bind()`. Two binds run one after the other, so combine effects first when you want concurrency.

## Pipelines

```kotlin
customers.find(id)
    .flatMap { inventory.reserve(sku) }             // the error type widens to the common supertype
    .map { it.sku }
    .tap { audit.record(it) }
    .catch { Effect.success(fallbackSku) }          // Effect<Sku, Nothing>
```

Recovery: `catch`, `catchIf`, `catchOnly { e: Subtype -> }`, `catchCause`, `catchDefect`, `match`, `result`, `exit`, `orDie`, `tapError`, `ignore`.

## Concurrency

`all`, `forEach`, `partition`, `validate` and `filter` take a `Concurrency`: `Sequential` (the default), `Unbounded` or `bounded(n)`.

```kotlin
Effect.all(a, b, concurrency = Concurrency.Unbounded)                  // Effect<Pair<A, B>, E>
Effect.forEach(skus, Concurrency.bounded(4)) { inventory.reserve(it) }
Effect.partition(orders, Concurrency.bounded(8)) { refund(it) }        // Partitioned(successes, failures)
Effect.validate(lines) { catalogue.price(it) }                         // fails with NonEmptyList<E>
webhook.race(poll)                                                     // first success wins
Effect.raceAll(mirrors.map { it.fetch(key) })
```

The first failure interrupts the other branches. The operator returns only after every branch has finished its cleanup.

Fibers are also available directly: `fork`, `forkDaemon`, `Fiber.join`, `await`, `interrupt`. A forked fiber is interrupted when its parent ends.

## Time and retries

One policy language, `Schedule`, drives both retries and repetition.

```kotlin
private val backoff = Schedule.exponential(200.milliseconds).jittered() and Schedule.recurs(3)

provider.charge(order, customer, amount)
    .retryWhile(backoff) { it is CheckoutError.ProviderUnavailable }
    .timeout(10.seconds) { CheckoutError.ProviderTimedOut }

provider.status(payment).repeatUntil(Schedule.spaced(2.seconds)) { it != PaymentStatus.Pending }
heartbeat.repeat(Schedule.fixed(30.seconds))
flaky.eventually()
```

`Schedule.recurs(3)` allows three recurrences, so a retried effect runs at most four times. `and` continues while both schedules continue and takes the longer delay. A defect or an interruption is never retried. Jitter draws from the runtime's `Random`, so a seed reproduces it.

`timeout` keeps the effect on the current thread and interrupts it. Blocking code that ignores `Thread.interrupt()` delays the timeout until it returns.

## Resources

`Effect.scoped { }` opens a scope. Finalizers run in reverse order when the block ends, whether it succeeded, failed or was interrupted. A function that acquires a resource declares that it needs a scope, and the compiler refuses a call that has none.

```kotlin
context(_: ResourceScope)
private fun hold(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock> =
    Effect.acquireRelease(inventory.reserve(line)) { reservation, exit ->
        when (exit) {
            is Exit.Success -> Effect.unit
            is Exit.Failure -> inventory.release(reservation)
        }
    }
```

Also: `ensuring`, `onExit`, `onError`, `onInterrupt`, `acquireUseRelease`.

## The pure core

Rules belong in pure functions that return a result4k `Result`. `result { }` writes them in the same direct style as `effect { }`, with no runtime.

```kotlin
fun quote(order: Order, rates: Rates): Result<Quote, QuoteError> = result {
    ensure(order.lines.isNotEmpty()) { QuoteError.EmptyOrder }
    val rate = rates.between(order.currency, rates.base).bind()
    Quote(order.total * rate)
}
```

`bind()` on a `Result`, `raise` and `ensure` also work inside `effect { }`, so an application service calls into the pure core without converting.

`validate` combines results and reports every failure. A `Rule` is a check that can be stored, narrowed and combined.

```kotlin
val withinLimit = Rule.of<Order, OrderError>({ it.total <= it.limit }) { OrderError.OverLimit(it.limit) }
val deliverable = Rule.of<Order, OrderError>({ it.address.isComplete }) { OrderError.NoAddress }

order.satisfying(allOf(withinLimit, deliverable))          // Result<Order, NonEmptyList<OrderError>>
validate(parse(name), parse(email)) { n, e -> Contact(n, e) }
```

An `Issue` carries the path to the part of the input an error is about. `at` places an error, `within` nests the issues of a part, and `validateAll` joins them.

```kotlin
fun tier(raw: RawTier): Result<Tier, NonEmptyList<Issue<String>>> =
    validateAll(positive(raw.upTo).at("upTo"), positive(raw.price).at("price"), ::Tier)

validateAll(raw.tiers.withIndex()) { (index, each) -> tier(each).within("tiers", "$index") }   // issues at tiers.1.upTo, tiers.2.price
```

## Optimistic concurrency

`Effect.optimistic` reads, decides with a pure function and writes. When the write reports that the state has moved on, it starts again from the read.

```kotlin
fun withdraw(id: AccountId, amount: Money): Effect<Account, AccountError> =
    Effect.optimistic(
        read = accounts.find(id),
        decide = { account -> account.withdraw(amount) },
        write = { _, withdrawn -> accounts.save(withdrawn) },
    ) { it is AccountError.Stale }
```

The write must refuse to overwrite a newer state, by a version column, a conditional update or a unique index. The default schedule retries five times with a jittered delay.

## Sagas

A saga is a sequence of steps that each name the action that undoes them. When a later step fails, dies or is interrupted, the completed steps are undone in reverse order.

```kotlin
fun place(order: Order): Effect<Receipt, CheckoutError> = Effect.saga {
    val reservation = inventory.reserve(order).compensate { inventory.release(it) }.bind()
    val charge = payments.charge(order).compensate { payments.refund(it) }.bind()
    orders.confirm(order, reservation, charge).bind()
}
```

Nothing is persisted. A saga does not survive a restart of the process.

## Interceptors

Code that builds effects names its operations. The runtime decides what happens around them.

```kotlin
fun charge(order: Order): Effect<Charge, PaymentError> =
    provider.charge(order).named("payments.charge", "order" to order.id.value)

val logging = Interceptor.observing { operation, elapsed, exit ->
    log.info("{} took {} and ended with {}", operation.name, elapsed, exit)
}
val runtime = EffectRuntime.create(interceptors = listOf(logging))
```

`Interceptor.around` opens something before a named effect and closes it after, on the same thread, which suits a log context or a span. In a Spring Boot application every `Interceptor` bean is applied in bean order.

Code inside a named effect adds what it learns with `Effect.annotate("order" to id)`, and an interceptor sees it when the effect ends.

A runtime also takes `FailureReporter`s. They are told about a defect on a fiber started by `runFork`, `runFuture` or `forkDaemon`, which nobody else would see, and about any effect marked with `reported()`.

## Durable queues

A `DurableQueue` keeps its messages in a `QueueStore` and delivers each at least once. A handler that fails, dies or runs past its lease sees the message again after a backoff, and a message that keeps failing is buried.

```kotlin
val emails = DurableQueue("emails", store, encode = Email::toJson, decode = Email::fromJson)

emails.offer(Email(to, subject), id = "welcome-$customerId")       // the id makes a second offer a no-op
emails.run { email -> mailer.send(email) }.forkDaemon()              // a worker
```

`QueueStore` is a port in `effect-core`. `InMemoryQueueStore` keeps messages in the process. `ExposedQueueStore` in `effect-exposed` keeps them in a SQL table and joins the open transaction, so an `offer` inside `exposed.transactional` is committed or rolled back with the work around it. That makes the queue an outbox. `effect-jedis` has a `QueueStore` on Valkey or Redis. `QueueStoreContract` in `effect-test` checks any other implementation against the same rules.

## Caches, rate limits and circuit breakers

```kotlin
val rates = provider::rate.cachedWithTTL(capacity = 200, timeToLive = 5.minutes).bind()   // making a cache is an effect
val limiter = RateLimiter(limit = 10, per = 1.seconds)
val breaker = CircuitBreaker(failureThreshold = 5, openFor = 30.seconds)

rates(Currency.USD)                                                  // called as the function, one lookup shared by every fiber that asks
limiter.limit("quotes", client.quote(symbol))                        // waits for a token
breaker.protect("payments", provider.charge(order), refused = { PaymentError.Unavailable })
```

A cache is shared by the code that holds the one that was made: make it inside a request and it lasts for that request, make it once at wiring and every request shares it. It keeps a failed lookup as it keeps a value, for the time to live you give failures. Its values sit behind a port, `CacheStore`, with an in-memory implementation and one on Valkey or Redis in `effect-jedis`. The limiter and the breaker hold one bucket or circuit per key. Both keep their state behind a port, `RateLimitStore` and `CircuitStore`, with an in-memory implementation, so the state can be moved to a store that several processes share.

## Running

```kotlin
val runtime = EffectRuntime.create()

runtime.runSync(effect)      // Result<A, E>, on the calling thread
runtime.runExit(effect)      // Exit<A, E>, never throws
runtime.runFork(effect)      // Fiber<A, E>
runtime.runFuture(effect)    // CompletableFuture<Result<A, E>>
```

`runSync` runs on the thread that calls it. Sequential code therefore keeps the caller's transaction, security context and MDC.

The runtime has three ports: `Clock`, `Random` and `FiberExecutor`. `FiberExecutor` is the concurrency backend. It defaults to virtual threads, and `platformThreads()`, `of(ThreadFactory)` and `of(Executor)` are supplied.

## Testing

`effect-test` provides a `TestRuntime` with virtual time. While a test is blocked in `runSync`, sleeps are skipped, so backoff and timeouts cost no real time.

```kotlin
@Test
fun `gives up after ten seconds when the provider hangs`() {
    val runtime = TestRuntime.create()

    val result = runtime.runSync(placeOrder(inventory, ScriptedProvider { Effect.never }).handle(command))

    assertEquals(Failure(CheckoutError.ProviderTimedOut), result)
    assertEquals(10.seconds, runtime.clock.elapsed())
}
```

For tests that assert on timing step by step, fork the effect with `runFork` and move time with `runtime.clock.adjust(duration)`.

## Spring

`effect-spring` auto-configures an `EffectRuntime` bean and closes it with the application context. It carries MDC, the security context and Micrometer context into forked fibers. `EffectTransactions.transactional(effect)` commits on success and rolls back on a typed failure, which `@Transactional` alone does not do.

```kotlin
@RestController
class OrderController(private val placeOrder: PlaceOrder, private val runtime: EffectRuntime) {
    @PostMapping("/orders")
    fun place(@RequestBody request: PlaceOrderRequest): ResponseEntity<*> =
        when (val result = runtime.runSync(placeOrder.handle(request.toCommand()))) {
            is Success -> ResponseEntity.status(201).body(OrderResponse.from(result.value))
            is Failure -> result.reason.toResponse()
        }
}
```

## Exposed

`effect-exposed` runs Exposed work as effects. It uses Exposed's own transactions and needs nothing from Spring's transaction or JDBC support.

```kotlin
class ExposedOrders(private val exposed: ExposedEffects, private val orders: OrderTable) : Orders {
    override fun <T : Order> save(order: T): Effect<T, Nothing> =
        exposed.transactional(write(order).andThen(announce(OrderEvent.of(order))))
            .orDie()
            .map { order }

    override fun awaitingRefund(): Effect<List<OrderId>, Nothing> = exposed.query {
        orders.selectAll().where { orders.state eq StoredState.Paid }.orderBy(orders.id).map { OrderId(it[orders.id]) }
    }
}
```

`query` joins the transaction open on the running fiber, or commits one of its own. `transactional` commits on success and rolls back on a typed failure, a defect or an interruption. Work forked onto other fibers runs on other threads and so outside the transaction.

In a Spring Boot application the module configures itself. It takes the `Database` from a `DataSource` bean, or from `effect.exposed.url`, `driver`, `username` and `password`, and provides an `ExposedEffects` bean.

## Modules

| Module | Purpose |
| --- | --- |
| `effect-core` | The effect type, runtime, schedules, scopes and concurrency primitives. Depends on result4k and the Kotlin standard library. |
| `effect-test` | `TestRuntime`, `TestClock`, assertion helpers and `QueueStoreContract`. |
| `effect-spring` | Spring Boot auto-configuration, context propagation and transactions. |
| `effect-exposed` | Exposed queries and transactions as effects, a `QueueStore` on a SQL table, and optional Spring Boot auto-configuration. |
| `effect-jedis` | A `CacheStore` and a `QueueStore` on Valkey or Redis, through Jedis. |
| `examples` | Eight worked examples, each with a test suite: a checkout over Spring MVC and Exposed, shipment planning, account health scoring, card authorisation, bank balances, bank transaction sync, a multi-currency ledger and a customer import. Listed in [examples/README.md](examples/README.md). Not published. |

## Licence

Copyright 2026 Alen Mujezinovic. Released under the Apache License 2.0. The full text is in [LICENSE](LICENSE).
