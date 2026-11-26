# Resilience

A `RateLimiter` keeps calls to a dependency under a rate, a `CircuitBreaker` stops calling a dependency that keeps failing, and `Effect.optimistic` changes stored state that other writers may change at the same time. Each one wraps an effect you already have. Retrying and timing out are in [Time and schedules](time.md).

The limiter and the breaker read the runtime's clock and keep their state in a store, which is a port you can implement. The examples run on a `TestRuntime`, whose virtual clock lets them show waits and open times without waiting.

## Rate limiting

`RateLimiter(limit, per)` allows `limit` runs per `per` for each key, with a token bucket. `limit` runs the effect once a token is free and, when none is, sleeps on the runtime's clock until one is. With two quotes a second, the third quote waits half a second for its token.

<<< ResilienceDocs.kt#limit waits on the clock for a token

`limitOrElse` never waits. When no token is free, it runs the alternative with the time until one is, so the caller can refuse the request or report when to retry.

<<< ResilienceDocs.kt#limitOrElse runs the alternative instead of waiting

Each key has a bucket of its own. Use one key for each thing with a limit of its own, such as a provider, a tenant or an account.

<<< ResilienceDocs.kt#each key has a bucket of its own

A bucket starts full and holds up to `burst` tokens, which defaults to `limit`. A larger burst lets a quiet caller make several calls at once and still keeps the long-run rate. A token comes back every `per / limit`.

<<< ResilienceDocs.kt#burst lets a full bucket run several at once

The buckets live in a `RateLimitStore`. The default, `InMemoryRateLimitStore`, keeps them in the process, so each process has its own limit. To hold one limit across several processes, implement `take` on a shared store: it takes a token from the bucket of a key and returns zero, or returns the time until the next token without taking one, as one atomic step. This store wraps the in-memory one and records each answer.

<<< ResilienceDocs.kt#decl:WatchedRateLimitStore

<<< ResilienceDocs.kt#a rate limit store is a port

## Circuit breaking

`CircuitBreaker(failureThreshold, openFor)` counts failures in a row for each key. `protect` runs the effect while the circuit is closed. After `failureThreshold` failures in a row the circuit opens, and for `openFor` every call fails at once with the error `refused` builds from the instant to try again, without reaching the dependency.

<<< ResilienceDocs.kt#decl:PaymentProvider

<<< ResilienceDocs.kt#the circuit opens after failures in a row

A defect always counts as a failure of the dependency. A typed error counts only when the `counts` predicate accepts it, which by default it does. Pass a predicate so that an answer from a healthy dependency, such as a declined card, leaves the circuit closed. An interruption counts as nothing.

<<< ResilienceDocs.kt#a business error leaves the circuit closed

Once `openFor` has passed, the circuit lets one call through as a trial and refuses the rest. A trial that succeeds closes the circuit, and one that fails opens it for another `openFor`.

<<< ResilienceDocs.kt#one trial goes through after the open time

Each key has a circuit of its own, so one failing dependency does not refuse calls to another.

<<< ResilienceDocs.kt#each key has a circuit of its own

The circuits live in a `CircuitStore`, and `InMemoryCircuitStore` keeps them in the process. Implement it on a shared store so that several processes open and close a circuit together. `admit` answers each call with an `Admission`: `Allowed` while the circuit is closed, `Trial` for the one call after the open time, and `Refused` with the instant to ask again. `record` reports the outcome of each admitted call.

<<< ResilienceDocs.kt#decl:WatchedCircuitStore

<<< ResilienceDocs.kt#a circuit store answers with an admission

## Optimistic concurrency

`Effect.optimistic(read, decide, write) { stale }` changes stored state without holding a lock. It runs `read`, gives the state to `decide`, and gives the state and the decision to `write`. When any of the three fails with an error that `stale` accepts, all three run again from `read`. The account store below lets another writer deposit once between the first read and the write, so the first write is stale.

<<< ResilienceDocs.kt#decl:AccountStore

<<< ResilienceDocs.kt#optimistic runs read, decide and write again when the write is stale

`decide` is a pure function that returns a result4k `Result`, because it may run several times. Keep the rules there, as [Pure code](pure-code.md) describes, and the effects in `read` and `write`. Nothing outside the three steps is repeated.

`write` must refuse to write over a state newer than the one it was given, by a version column, a conditional update or a unique index, and report that refusal as an error `stale` accepts. Without that refusal a lost update goes unnoticed. Any error that `stale` does not accept fails the effect at once.

<<< ResilienceDocs.kt#optimistic fails at once on any other error

The default schedule retries five times with a jittered delay that starts at five milliseconds and doubles. Pass `schedule` to change it. When the schedule ends, the effect fails with the last stale error, so the caller decides what to do under contention that does not let up.

<<< ResilienceDocs.kt#optimistic gives up when the schedule ends

With the default schedule, a write that is always stale runs six times and the delays pass on the runtime's clock.

<<< ResilienceDocs.kt#the default schedule retries five times with backoff
