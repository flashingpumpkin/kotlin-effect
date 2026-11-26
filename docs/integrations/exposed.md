# Exposed

The `effect-exposed` module runs Exposed code as effects, keeps a durable queue on a SQL table and auto-configures both in a Spring Boot application. The examples on this page use H2 in memory and this table:

<<< ExposedDocs.kt#decl:StockTable

## Running Exposed code

`ExposedEffects` wraps an Exposed `Database`. `query` runs a block with Exposed's `JdbcTransaction` as its receiver and succeeds with what the block returns. Outside a transaction, the block runs in a short transaction of its own that commits when the block returns. A throw is a defect.

<<< ExposedDocs.kt#query runs exposed code as an effect

`attempt` runs a block in the same way and turns an exception it throws into a typed error with the function you give it. Use it for the failures your domain expects, such as a unique key that is already taken. `InterruptedException` is never mapped.

<<< ExposedDocs.kt#attempt turns a throw into a typed error

When `attempt` runs in a transaction of its own, a typed error rolls that transaction back. When it joins an open transaction, the transaction stays open, and the database decides whether it can still be used: H2 and MySQL carry on, PostgreSQL refuses further statements until the rollback.

## Transactions

`transactional` runs an effect in a transaction. It commits when the effect succeeds and rolls back when the effect fails with a typed error, dies with a defect or is interrupted. Beginning and completing cannot be interrupted, and completion always runs. A failure to begin, commit or roll back is a defect. The extension `effect.transactional(exposed)` does the same.

<<< ExposedDocs.kt#transactional commits on success and rolls back on a typed failure

`TransactionSettings` chooses the isolation level and whether the transaction may write. `TransactionSettings.Default` leaves the isolation to the database and allows writes.

| Setting | Values |
| --- | --- |
| `TransactionIsolation` | `Default`, `ReadCommitted`, `RepeatableRead`, `Serializable` |
| `TransactionAccess` | `ReadWrite`, `ReadOnly` |

<<< ExposedDocs.kt#transaction settings

## Joining the open transaction

A transaction belongs to the thread of the fiber that opened it. `query`, `attempt` and `transactional` look for a transaction of their database on the running fiber's thread and join it when there is one, so every query inside a `transactional` effect uses the same connection.

<<< ExposedDocs.kt#effects join the open transaction

A nested `transactional` joins the outer one and ignores its own settings. When it fails, the outer transaction is marked to roll back: if the outer effect recovers and succeeds anyway, the transaction rolls back and the outer effect dies.

A transaction opened by Exposed's own `transaction { }` is joined in the same way, and its owner decides how it ends. `runSync` runs the effect on the calling thread, so code already inside `transaction { }` can call it.

<<< ExposedDocs.kt#effects join a transaction exposed opened

Work forked onto other fibers runs on other threads and is outside the transaction. That includes the branches of `Effect.forEach` with `Concurrency.Unbounded` and of other concurrent combinators. A forked query opens a transaction of its own and does not see uncommitted work.

<<< ExposedDocs.kt#forked work runs outside the transaction

JDBC drivers generally ignore `Thread.interrupt()`. A timeout or an interruption around a query therefore takes effect when the query returns, not while it runs. Set a query timeout in the database or the driver when a query must be cut off.

## A queue on a table

`ExposedQueueStore` is a `QueueStore` on a SQL table, for the [durable queues](../guide/durable-queues.md) of `effect-core`. `QueueTable` describes the table. The table name is always yours to give, and the store does not create the table: create it with your migrations or with `SchemaUtils.create`. Instants are stored as epoch milliseconds, and the primary key is the queue and the id.

<<< ExposedDocs.kt#the queue table

A claim is a conditional update of each row, so two workers cannot lease the same message, and no database-specific locking clause is used. Run `QueueStoreContract` from [Testing](../guide/testing.md) against the database you deploy on.

## The outbox pattern

Every call of `ExposedQueueStore` joins the transaction that is open on the calling fiber's thread. An `offer` inside `transactional` is therefore committed or rolled back with the work around it. Record a change and the message that announces it in one transaction, and let a worker deliver the message after the commit.

<<< ExposedDocs.kt#an offer inside a transaction is an outbox

The worker is an ordinary `DurableQueue.run`, forked when the application starts. Its handler is called at least once per message, so it must be safe to repeat.

## Spring Boot

With Spring Boot on the classpath, the module auto-configures an Exposed `Database`, an `ExposedEffects` bean and, when asked, a `QueueStore`. An application bean of any of these types takes precedence over the auto-configured one. The examples below use this runner:

<<< ExposedDocs.kt#decl:autoConfigured

The `Database` comes from the application's single `DataSource` bean when there is one.

<<< ExposedDocs.kt#a database from a data source bean

Without a `DataSource`, it comes from the `effect.exposed` properties. Without either, there is no `Database` and no `ExposedEffects`, and the application still starts.

| Property | Meaning |
| --- | --- |
| `effect.exposed.url` | A `jdbc:` URL. A blank URL means the connection is not configured |
| `effect.exposed.driver` | The driver class. Left blank, Exposed picks it from the URL |
| `effect.exposed.username` | The user |
| `effect.exposed.password` | The password, which is masked when printed |

<<< ExposedDocs.kt#a database from properties

`ExposedProperties` and `ExposedQueueProperties` hold the bound values and parse them.

<<< ExposedDocs.kt#how the properties are read

`effect.exposed.queue.table` names the table of a `QueueTable` bean, and with it the auto-configuration provides an `ExposedQueueStore` as the application's `QueueStore`. There is no default name, and a blank name stops the application from starting.

<<< ExposedDocs.kt#a queue store from the table property

A `QueueTable` bean of your own does the same, and the property is then ignored.

<<< ExposedDocs.kt#a queue store from a table bean

With neither a table name nor a `QueueTable` bean, no store is provided.

<<< ExposedDocs.kt#no table name means no store
