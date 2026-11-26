# Caching

A cache goes in front of an effect or in front of a function that returns one. The result has the same shape as what it caches, so the code that calls it does not change. Time to live is kept on the runtime's clock, so a test moves time forward instead of waiting. The examples run on a `TestRuntime`, which [Testing](testing.md) covers.

## One effect

`cached` turns an effect into an effect that runs it once and gives its outcome to every later caller. Allocating the cache is itself an effect, so `cached` returns an effect of an effect: run the outer one once and keep the inner one.

<<< CachingDocs.kt#cached runs the effect once

`cachedWithTTL` keeps the outcome for a time to live and runs the effect again on the first call after that.

<<< CachingDocs.kt#cachedWithTTL runs the effect again once the outcome is old

`cachedInvalidateWithTTL` also returns an effect that drops the cached outcome, so the next call runs the effect again.

<<< CachingDocs.kt#cachedInvalidateWithTTL also returns an effect that drops the outcome

These operators keep a failure as well as a success, for as long as they would keep a value. Fibers that call while the effect is running wait for that one run. When the run is interrupted, nothing is kept and the next caller runs the effect again.

## A function

`cached` on a function that returns an effect gives an effect that makes a `Cache`. Bind it, and call the result exactly as the function is called. The capacity is the number of outcomes the cache holds.

<<< CachingDocs.kt#decl:RateProvider

<<< CachingDocs.kt#a function with a cache in front is called as before

`Effect.cached` does the same for a lambda and takes the time to live as a parameter.

<<< CachingDocs.kt#Effect cached puts a cache in front of a lambda

Because a `Cache` is a function of the same type, it goes wherever the function went.

<<< CachingDocs.kt#a cache goes wherever the function went

## Who shares a cache

Making a cache is an effect, and each run of that effect makes a new cache. A cache is shared by the code that holds the one that was made, and by nothing else. There is no hidden registry and nothing ambient: where the cache is made decides how long it lasts.

A cache made inside an effect lasts for one run of that effect. Here each request looks a currency up once, and the second request starts with an empty cache.

<<< CachingDocs.kt#a cache made inside an effect lasts for one run of it

The same holds for a block inside a run. Two `Effect.scoped` blocks that each make a cache do not see each other's values.

<<< CachingDocs.kt#two scoped blocks that each make a cache share nothing

A cache made once, where the application is wired, is shared by every run that is handed it.

<<< CachingDocs.kt#a cache made once is shared by every run

## What a cache keeps

Fibers that ask for the same input at the same time share one lookup. Here ten fibers ask for one rate while the provider has not yet answered, and the provider is asked once.

<<< CachingDocs.kt#fibers that ask together share one lookup

`cachedWithTTL` keeps an outcome for a time to live on the runtime's clock. After that, the next call looks the input up again.

<<< CachingDocs.kt#an outcome is looked up again after its time to live

A failed lookup is an outcome and is kept like a value. The provider below is asked once, and the second call gets the failure it already had.

<<< CachingDocs.kt#a failed lookup is kept

That protects a provider that is failing from being asked again by every caller, and it means a failure stays for as long as a value would. Give `cachedWithTTL` a function of the outcome to keep failures for a shorter time than successes.

<<< CachingDocs.kt#a failure can be kept for a shorter time than a success

A defect is kept in the same way. A lookup that was interrupted is not kept, and the next caller starts it again.

When the cache would hold more outcomes than its capacity, it drops the one that was used longest ago. A call counts as a use, so an input in demand stays.

<<< CachingDocs.kt#the input used longest ago is dropped at capacity

An outcome that has outlived its time stays in the cache, and in `size`, until it is asked for again or pushed out by capacity. A capacity below one is a defect of the effect that makes the cache.

## The controls of a cache

`Cache.make` is what the other entry points are built on. It takes the capacity, a time to live for each outcome and the lookup. `get` does what calling the cache does, `contains` says whether an outcome is held and `size` counts them.

<<< CachingDocs.kt#Cache make takes a time to live for each outcome

`refresh` looks an input up again in place. Until the new value is there, and for good when the refresh fails, the cache keeps returning what it had.

<<< CachingDocs.kt#refresh keeps the old value until the new one is there

`set` keeps a value as if it had just been looked up, for example after a write that knows the new value.

<<< CachingDocs.kt#set keeps a value without a lookup

`invalidate` forgets one input and `invalidateAll` forgets every input, so the next call looks them up. Both forget a failure as well as a value.

<<< CachingDocs.kt#invalidate and invalidateAll forget inputs

## More than one input

A function of two inputs gets a `Cache2`, which is called with two arguments and whose controls take the same two. The inputs together are the key.

<<< CachingDocs.kt#a function of two inputs is cached by both

Pass `key` to `Effect.cached` when only part of the input, or some value worked out from it, says which outcome it is. Inputs with equal keys share one outcome.

<<< CachingDocs.kt#a key says which inputs share an outcome

A function of three inputs gets a `Cache3`.

<<< CachingDocs.kt#a function of three inputs is cached by all three

## Stores

A `Cache` keeps its values in a `CacheStore`. `cached` with a capacity uses an `InMemoryCacheStore`, which lives in the memory of one process. Pass a store to put the values elsewhere. The [Valkey and Redis](../integrations/redis.md) page describes the store in `effect-jedis`.

<<< CachingDocs.kt#a store holds the values of a cache

A store answers `CacheLookup.Hit` with the value or `CacheLookup.Miss`. Two caches on one store share its values, which is how several parts of an application, or several processes on a remote store, use one set of cached values.

<<< CachingDocs.kt#two caches on one store share its values

A store holds values only. A cache on a store keeps failed lookups in its own memory, the last thousand of them, so a failure is not shared between processes.

The port has five calls: `get`, `put` with a time to live, `remove`, `clear` and `size`.

<<< CachingDocs.kt#a store is driven directly

Fibers in one process that ask for an input together share one lookup, whatever the store. Two processes on one remote store may both look an input up when both miss at the same moment. When a store fails, the cache reports the failure to the runtime's `FailureReporter`s and carries on as if the store had missed, so a store that is down costs lookups and not requests. [Observability](observability.md) covers reporters.
