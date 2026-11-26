# kotlin-effect

Typed, composable effects for Kotlin on the JVM. Nothing suspends. A fiber is a thread, virtual by default, so the library works under Spring MVC, JDBC and any other blocking stack.

An `Effect<A, E>` describes a computation that succeeds with an `A` or fails with a typed error `E`. Building one runs nothing. An `EffectRuntime` runs it at the edge of the program and returns a result4k `Result<A, E>`.

<<< IndexDocs.kt#decl:RefundOrder

<<< IndexDocs.kt#a refund at the edge of the program

## What it gives you

| Need | Where to read |
| --- | --- |
| Describe work that can fail, and say how in the type | [Creating effects](guide/effects.md), [Errors](guide/errors.md) |
| Write it as ordinary Kotlin | [Direct style](guide/direct-style.md), [Pipelines](guide/pipelines.md) |
| Keep the rules of a domain in pure functions | [Pure code](guide/pure-code.md) |
| Do several things at once and stop the rest when one fails | [Concurrency](guide/concurrency.md), [Fibers and interruption](guide/fibers.md) |
| Time out, retry, repeat | [Time and schedules](guide/time.md) |
| Release what you acquired and undo what you did | [Resources and sagas](guide/resources.md) |
| Share state between fibers | [State](guide/state.md), [Coordination](guide/coordination.md) |
| Protect a dependency | [Caching](guide/caching.md), [Resilience](guide/resilience.md) |
| Hand work over reliably | [Durable queues](guide/durable-queues.md) |
| Log, time and trace without touching domain code | [Observability](guide/observability.md) |
| Test all of it without waiting | [Testing](guide/testing.md) |

Every example on this site is taken from a test that compiles and passes with the library.

## Getting it

The modules are published to GitHub Packages under the group `io.effectivelabs`. Consumers need JDK 21 and Kotlin 2.4 or later, because the API uses context parameters.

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

| Module | Purpose |
| --- | --- |
| `effect-core` | The effect type, the runtime and everything in the guide. Depends on result4k and the Kotlin standard library. |
| `effect-test` | A runtime with virtual time, assertion helpers and a contract for queue stores. |
| `effect-spring` | Spring Boot auto-configuration, context propagation and transactions. |
| `effect-exposed` | Exposed queries and transactions as effects, and a queue store on a SQL table. |

## Two kinds of failure

A typed error is part of the signature, and the caller must deal with it. A defect is a bug or an unexpected throw. It passes through typed recovery and surfaces as a `FiberFailure` from `runSync`. [Errors](guide/errors.md) covers both.

## Reference

The [API reference](https://flashingpumpkin.github.io/kotlin-effect/api/) is generated from the documentation in the source.
