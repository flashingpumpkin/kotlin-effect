package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.ResourceScope
import io.effectivelabs.effect.acquireCloseable
import io.effectivelabs.effect.acquireRelease
import io.effectivelabs.effect.acquireUseRelease
import io.effectivelabs.effect.addFinalizer
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.compensate
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.ensuring
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forkIn
import io.effectivelabs.effect.forkScoped
import io.effectivelabs.effect.onError
import io.effectivelabs.effect.onExit
import io.effectivelabs.effect.onInterrupt
import io.effectivelabs.effect.saga
import io.effectivelabs.effect.scoped
import io.effectivelabs.effect.scopedWith
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import io.effectivelabs.effect.timeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ResourcesDocs {
    data object Declined

    data class OutOfStock(val sku: String)

    sealed interface CheckoutError {
        data object CardDeclined : CheckoutError
        data object NoCourier : CheckoutError
    }

    class Pool {
        val log = CopyOnWriteArrayList<String>()

        fun borrow(name: String): Effect<String, Nothing> = Effect.sync {
            log += "borrowed $name"
            name
        }

        fun giveBack(connection: String): Effect<Unit, Nothing> = Effect.sync { log += "returned $connection" }

        fun discard(connection: String): Effect<Unit, Nothing> = Effect.sync { log += "discarded $connection" }
    }

    class LabelPrinter : AutoCloseable {
        val printed = CopyOnWriteArrayList<String>()
        var closed = false

        fun print(label: String) {
            printed += label
        }

        override fun close() {
            closed = true
        }
    }

    class Shop(private val cardAccepted: Boolean = true) {
        val log = CopyOnWriteArrayList<String>()

        fun reserve(sku: String): Effect<String, CheckoutError> = record("reserved $sku", "reservation-$sku")

        fun release(reservation: String): Effect<Unit, Nothing> = record("released $reservation", Unit)

        fun charge(pence: Int): Effect<String, CheckoutError> =
            if (cardAccepted) record("charged $pence", "payment-$pence") else Effect.fail(CheckoutError.CardDeclined)

        fun refund(payment: String): Effect<Unit, Nothing> = record("refunded $payment", Unit)

        fun ship(reservation: String): Effect<String, CheckoutError> = record("shipped $reservation", "parcel-1")

        private fun <A> record(entry: String, value: A): Effect<A, Nothing> = Effect.sync {
            log += entry
            value
        }
    }

    context(_: ResourceScope) fun connect(pool: Pool, name: String): Effect<String, Nothing> =
        Effect.acquireRelease(pool.borrow(name)) { connection -> pool.giveBack(connection) }

    private val runtime = EffectRuntime.create()

    @Test
    fun `ensuring runs however the effect ends`() {
        val log = CopyOnWriteArrayList<String>()
        val charge: Effect<String, Declined> = Effect.fail(Declined)

        val tracked = charge.ensuring(Effect.sync { log += "charge attempt recorded" })

        assertEquals(Failure(Declined), runtime.runSync(tracked))
        assertEquals(listOf("charge attempt recorded"), log)
    }

    @Test
    fun `onExit sees how the effect ended`() {
        val seen = CopyOnWriteArrayList<Exit<String, Nothing>>()

        val shipped = Effect.success("parcel-7").onExit { exit -> Effect.sync { seen += exit } }

        assertEquals(Success("parcel-7"), runtime.runSync(shipped))
        assertEquals(listOf<Exit<String, Nothing>>(Exit.Success("parcel-7")), seen)
    }

    @Test
    fun `onError runs only when the effect does not succeed`() {
        val alerts = CopyOnWriteArrayList<String>()
        fun reserve(sku: String): Effect<String, OutOfStock> =
            Effect.defer { if (sku == "kettle") Effect.success(sku) else Effect.fail(OutOfStock(sku)) }
                .onError { cause -> Effect.sync { alerts += "could not reserve: ${cause.failures}" } }

        runtime.runSync(reserve("kettle"))
        runtime.runSync(reserve("toaster"))

        assertEquals(listOf("could not reserve: [OutOfStock(sku=toaster)]"), alerts)
    }

    @Test
    fun `acquireUseRelease releases what it acquired`() {
        val pool = Pool()

        val stock: Effect<String, Declined> = Effect.acquireUseRelease(
            acquire = pool.borrow("stock-db"),
            use = { connection -> Effect.success("12 kettles via $connection") },
        ) { connection -> pool.giveBack(connection) }

        assertEquals(Success("12 kettles via stock-db"), runtime.runSync(stock))
        assertEquals(listOf("borrowed stock-db", "returned stock-db"), pool.log)
    }

    @Test
    fun `acquireUseRelease can release by the exit of use`() {
        val pool = Pool()

        val payment: Effect<String, Declined> = Effect.acquireUseRelease(
            acquire = pool.borrow("payments-db"),
            use = { _ -> Effect.fail(Declined) },
        ) { connection, exit -> if (exit is Exit.Failure) pool.discard(connection) else pool.giveBack(connection) }

        assertEquals(Failure(Declined), runtime.runSync(payment))
        assertEquals(listOf("borrowed payments-db", "discarded payments-db"), pool.log)
    }

    @Test
    fun `scoped releases in reverse order`() {
        val pool = Pool()

        val report: Effect<String, Nothing> = Effect.scoped {
            val orders = Effect.acquireRelease(pool.borrow("orders-db")) { connection -> pool.giveBack(connection) }.bind()
            val stock = Effect.acquireRelease(pool.borrow("stock-db")) { connection -> pool.giveBack(connection) }.bind()
            "report from $orders and $stock"
        }

        assertEquals(Success("report from orders-db and stock-db"), runtime.runSync(report))
        assertEquals(
            listOf("borrowed orders-db", "borrowed stock-db", "returned stock-db", "returned orders-db"),
            pool.log,
        )
    }

    @Test
    fun `a function that acquires needs a scope`() {
        val pool = Pool()

        val count: Effect<Int, Nothing> = Effect.scoped {
            val connection = connect(pool, "orders-db").bind()
            connection.length
        }

        assertEquals(Success(9), runtime.runSync(count))
        assertEquals(listOf("borrowed orders-db", "returned orders-db"), pool.log)
    }

    @Test
    fun `acquireRelease can release by the exit of the scope`() {
        val pool = Pool()

        val payment: Effect<String, Declined> = Effect.scoped {
            Effect.acquireRelease(pool.borrow("payments-db")) { connection, exit ->
                if (exit is Exit.Failure) pool.discard(connection) else pool.giveBack(connection)
            }.bind()
            Effect.fail(Declined).bind()
        }

        assertEquals(Failure(Declined), runtime.runSync(payment))
        assertEquals(listOf("borrowed payments-db", "discarded payments-db"), pool.log)
    }

    @Test
    fun `acquireCloseable closes an AutoCloseable`() {
        val printer = LabelPrinter()

        val labelled: Effect<Unit, Nothing> = Effect.scoped {
            val open = Effect.acquireCloseable(Effect.sync { printer }).bind()
            open.print("order 42")
        }

        runtime.runSync(labelled)

        assertEquals(listOf("order 42"), printer.printed)
        assertTrue(printer.closed)
    }

    @Test
    fun `addFinalizer runs with the exit of the scope`() {
        val audit = CopyOnWriteArrayList<String>()

        val order: Effect<String, Declined> = Effect.scoped {
            Effect.addFinalizer { exit -> Effect.sync { audit += if (exit is Exit.Success) "placed" else "abandoned" } }.bind()
            Effect.fail(Declined).bind()
        }

        assertEquals(Failure(Declined), runtime.runSync(order))
        assertEquals(listOf("abandoned"), audit)
    }

    @Test
    fun `finalizers run in reverse order`() {
        val log = CopyOnWriteArrayList<String>()

        val shutdown: Effect<Unit, Nothing> = Effect.scoped {
            Effect.addFinalizer { Effect.sync { log += "close the database" } }.bind()
            Effect.addFinalizer { Effect.sync { log += "stop the web server" } }.bind()
            Effect.addFinalizer { Effect.sync { log += "drain the queue" } }.bind()
        }

        runtime.runSync(shutdown)

        assertEquals(listOf("drain the queue", "stop the web server", "close the database"), log)
    }

    @Test
    fun `scopedWith passes the scope as a value`() {
        val pool = Pool()

        val count: Effect<Int, Nothing> = Effect.scopedWith { scope ->
            pool.borrow("orders-db")
                .flatMap { connection -> scope.addFinalizer { pool.giveBack(connection) }.map { connection.length } }
        }

        assertEquals(Success(9), runtime.runSync(count))
        assertEquals(listOf("borrowed orders-db", "returned orders-db"), pool.log)
    }

    @Test
    fun `a scope made by hand lives until it is closed`() {
        val pool = Pool()
        val scope: ResourceScope.Closeable = expectSuccess(runtime.runSync(ResourceScope.make()))

        runtime.runSync(context(scope) { connect(pool, "reports-db") })
        assertEquals(listOf("borrowed reports-db"), pool.log)

        runtime.runSync(scope.close(Exit.success(Unit)))
        assertEquals(listOf("borrowed reports-db", "returned reports-db"), pool.log)
    }

    @Test
    fun `forkScoped stops the fiber when the scope closes`() {
        val log = CopyOnWriteArrayList<String>()

        val program: Effect<Unit, Nothing> = Effect.scoped {
            val started = Deferred.make<Unit, Nothing>().bind()
            val heartbeat = started.succeed(Unit).andThen(Effect.never).onInterrupt(Effect.sync { log += "heartbeat stopped" })
            heartbeat.forkScoped().bind()
            started.await().bind()
            log += "orders imported"
        }

        runtime.runSync(program)

        assertEquals(listOf("orders imported", "heartbeat stopped"), log)
    }

    @Test
    fun `forkIn outlives the fiber that forked it`() {
        val log = CopyOnWriteArrayList<String>()

        val program: Effect<Unit, Nothing> = Effect.scopedWith { scope ->
            effect {
                val started = Deferred.make<Unit, Nothing>().bind()
                val watcher = started.succeed(Unit).andThen(Effect.never).onInterrupt(Effect.sync { log += "watcher stopped" })
                val parent = watcher.forkIn(scope).fork().bind()
                parent.join().bind()
                started.await().bind()
                log += "parent finished"
            }
        }

        runtime.runSync(program)

        assertEquals(listOf("parent finished", "watcher stopped"), log)
    }

    @Test
    fun `a saga undoes completed steps in reverse order`() {
        val shop = Shop(cardAccepted = false)

        val checkout: Effect<String, CheckoutError> = Effect.saga {
            val reservation = shop.reserve("kettle").compensate { shop.release(it) }.bind()
            val payment = shop.charge(2_500).compensate { shop.refund(it) }.bind()
            shop.ship(reservation).bind() + " paid by $payment"
        }

        assertEquals(Failure(CheckoutError.CardDeclined), runtime.runSync(checkout))
        assertEquals(listOf("reserved kettle", "released reservation-kettle"), shop.log)
    }

    @Test
    fun `a saga that succeeds undoes nothing`() {
        val shop = Shop()

        val checkout: Effect<String, CheckoutError> = Effect.saga {
            val reservation = shop.reserve("kettle").compensate { shop.release(it) }.bind()
            shop.charge(2_500).compensate { shop.refund(it) }.bind()
            shop.ship(reservation).bind()
        }

        assertEquals(Success("parcel-1"), runtime.runSync(checkout))
        assertEquals(listOf("reserved kettle", "charged 2500", "shipped reservation-kettle"), shop.log)
    }

    @Test
    fun `a compensated step stays interruptible`() {
        val testRuntime = TestRuntime.create()
        val shop = Shop()
        val courier: Effect<String, CheckoutError> = Effect.never

        val checkout: Effect<String, CheckoutError> = Effect.saga {
            shop.reserve("kettle").compensate { shop.release(it) }.bind()
            shop.charge(2_500).compensate { shop.refund(it) }.bind()
            courier.timeout(10.seconds) { CheckoutError.NoCourier }.bind()
        }

        assertEquals(Failure(CheckoutError.NoCourier), testRuntime.runSync(checkout))
        assertEquals(
            listOf("reserved kettle", "charged 2500", "refunded payment-2500", "released reservation-kettle"),
            shop.log,
        )
    }
}
