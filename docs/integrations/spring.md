# Spring Boot

The `effect-spring` module auto-configures an `EffectRuntime` for a Spring Boot application, carries thread-bound context such as the MDC into forked fibers, and runs effects in Spring-managed transactions. Add it to the application's dependencies. The examples on this page start a context with Spring Boot's `ApplicationContextRunner`:

<<< SpringDocs.kt#decl:contexts

## The runtime bean

`EffectAutoConfiguration` provides an `EffectRuntime` bean unless the application defines one. Inject it wherever effects are run.

<<< SpringDocs.kt#the runtime bean

The runtime takes its ports from the application's beans and falls back to the library defaults when there are none.

| Bean type | Used as | Default |
| --- | --- | --- |
| `Clock` | The runtime's clock | `Clock.system()` |
| `Random` | The runtime's randomness | `Random.system()` |
| `FiberExecutor` | The backend that starts forked fibers | `FiberExecutor.virtualThreads()` |
| `Interceptor` | Wraps every named effect, in bean order | none |
| `FailureReporter` | Told about failures nobody sees | none |

<<< SpringDocs.kt#the runtime takes its ports from beans

[Observability](../guide/observability.md) describes interceptors and reporters. With several `Interceptor` beans, give them an `@Order` to decide which one is outermost.

The runtime is closed with the application context. Closing it interrupts the fibers started by `runFork` and `forkDaemon` and waits for them to end, so their finalizers run before the application stops.

<<< SpringDocs.kt#the runtime is closed with the context

## Calling effects from a controller

A controller runs an effect with `runSync`. The effect runs as the root fiber on the request's thread, so sequential code keeps the request's transaction, security context and MDC. Map the `Result` to a response.

<<< SpringDocs.kt#decl:StockController

<<< SpringDocs.kt#runSync in a controller

The request's thread blocks while the effect runs. With Spring MVC on virtual threads, that block costs little.

## Context in forked fibers

A forked fiber runs on a thread of its own, which does not have the thread-local context of the thread that forked it. The runtime's executor is a `ContextPropagatingFiberExecutor` that applies every `FiberContextPropagator` bean. Each propagator captures one kind of context on the forking thread when a fiber is forked, and its `FiberContextSnapshot` installs that context around the fiber on the new thread and removes it afterwards.

The auto-configuration registers a propagator for each library it finds on the classpath.

| Propagator | Carries | Registered when the classpath has |
| --- | --- | --- |
| `MdcFiberContextPropagator` | The SLF4J MDC | SLF4J |
| `SecurityContextFiberContextPropagator` | The Spring Security context | Spring Security |
| `MicrometerFiberContextPropagator` | Every thread-local registered with Micrometer's context-propagation library, such as the current Observation | `io.micrometer:context-propagation` |

A correlation id put in the MDC by a request filter therefore appears in the log lines of the fibers the request forks.

<<< SpringDocs.kt#the MDC reaches forked fibers

Each propagator comes from a nested configuration of `EffectAutoConfiguration` that applies only when its library is present. With all three libraries on the classpath, all three are registered.

<<< SpringDocs.kt#a propagator for each library on the classpath

The security context set on the forking thread is the one a forked fiber sees.

<<< SpringDocs.kt#the security context reaches forked fibers

A thread-local registered with Micrometer's `ContextRegistry` travels the same way.

<<< SpringDocs.kt#micrometer thread locals reach forked fibers

For a thread-local of your own, implement `FiberContextPropagator` and declare it as a bean. This one carries a tenant id kept in the `ThreadLocal` `currentTenant`. `capture` runs on the forking thread. `wrap` returns the runnable that the new thread runs, and it should restore the thread's previous context when the fiber ends, because a pooled thread is used again.

<<< SpringDocs.kt#decl:TenantPropagator

<<< SpringDocs.kt#a propagator of your own

Outside Spring, or for a runtime you build yourself in a test context, wrap the executor by hand.

<<< SpringDocs.kt#propagation without spring

## Transactions

When the application has a single `PlatformTransactionManager`, the auto-configuration also provides `EffectTransactions`. Its `transactional` runs an effect in a Spring-managed transaction, and the extension `effect.transactional(transactions)` does the same. Both take an optional `TransactionDefinition`. The default is propagation REQUIRED with the default isolation.

<<< SpringDocs.kt#the transactions bean follows the transaction manager

The transaction begins on the fiber that runs the effect and is bound to that fiber's thread. It commits when the effect succeeds and rolls back when the effect fails with a typed error, dies with a defect or is interrupted. Beginning and completing cannot be interrupted, and completion always runs. A failure to begin, commit or roll back is a defect. A nested `transactional` joins the outer transaction under the default propagation, so a failure after it rolls back its work too.

<<< SpringDocs.kt#a transaction commits on success and rolls back on a typed failure

A `TransactionDefinition` sets propagation, isolation, a timeout or read-only access.

<<< SpringDocs.kt#a transaction definition sets how the transaction behaves

Work the effect forks onto other fibers runs on other threads and is outside the transaction. That includes the branches of `Effect.forEach` with `Concurrency.Unbounded` and of other concurrent combinators.

The [API reference](https://flashingpumpkin.github.io/kotlin-effect/api/) lists the signatures of `EffectTransactions`. An application that uses Exposed can use the transactions of the [Exposed](exposed.md) integration instead.
