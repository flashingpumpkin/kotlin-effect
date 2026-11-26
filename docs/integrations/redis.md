# Valkey and Redis

The `effect-jedis` module keeps the values of a [cache](../guide/caching.md) and the messages of a [durable queue](../guide/durable-queues.md) on a Valkey or Redis server, through the Jedis client. Both are implementations of ports in `effect-core`, `CacheStore` and `QueueStore`, so the code that uses a cache or a queue does not change when the store does.

## Building the stores

`JedisStores` wraps one Jedis client and builds the stores on it. Creating, configuring and closing the client stays with you.

<<< JedisDocs.kt#the stores are built on one client

`connections` is the number of calls that reach the client at once. Further calls wait their turn in `JedisStores`. Keep the number at or below the size of the client's connection pool, which is eight unless the client was configured otherwise. The limit exists because the pool inside Jedis spins on a thread while it opens connections for more callers than it has room for. On virtual threads, which fibers use by default, that can stop the connections from ever opening.

A call blocks the fiber's thread on the socket and does not respond to interruption. A timeout or an interruption around a call takes effect when the call returns, so set a socket timeout on the client.

## A cache store

`cache` gives a `CacheStore` under a name. Each value is one string key on the server, `name:key`, written with the time to live as its expiry. The server drops the key when the time is up, so the runtime's clock plays no part and a test that moves a fake clock does not expire anything.

Two stores with one name share their values, in one process or in several. Here two clients stand for two processes, and the second finds what the first looked up.

<<< JedisDocs.kt#a cache on the server is shared by the processes that name it

Values are stored as text. `encodeValue` and `decodeValue` turn a value into text and back, with whatever serialiser the application already uses. `encodeKey` does the same for keys and defaults to `toString`. It must give different text for different keys.

<<< JedisDocs.kt#a value is turned into text and back

`clear` and `size` walk the keys of the cache with `SCAN`. That costs time in proportion to the number of keys on the server, so keep both out of request paths. A cache on a store keeps failed lookups in its own memory, as [Caching](../guide/caching.md) describes, and they are not shared through the server.

## A queue store

`queue` gives a `QueueStore` whose keys start with a prefix. A `DurableQueue` on it behaves as it does on any other store: a message is offered under an id, leased to one worker at a time, retried and buried.

<<< JedisDocs.kt#a durable queue keeps its messages on the server

Every operation of the store is one server-side script, so it is atomic and two workers cannot lease one message. The keys of a queue are named `prefix:{queue}:...`, and the braces put them in one hash slot, so the store also works on a cluster. Instants are kept to the millisecond and come from the worker that calls, so workers should keep their clocks in step.

Messages last as long as the server keeps them. Turn persistence on for a queue that must survive a restart of the server. Unlike the queue on a SQL table in [Exposed](exposed.md), an offer here is not part of a database transaction, so this store does not make an outbox.

## Checking against a server

`effect-test` has a contract for each port. Run both against the server you deploy on. The cache contract waits for real time to pass, because the server keeps the time to live.

<<< JedisDocs.kt#the contracts check the stores against a server

The tests of this module start a server of their own. They run `valkey-server` or `redis-server` from the path, or the program named by the environment variable `EFFECT_REDIS_SERVER`.
