package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Binder
import io.effectivelabs.effect.BinderDsl
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.catch
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.ensure
import io.effectivelabs.effect.ensureNotNull
import io.effectivelabs.effect.raise
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DirectStyleDocs {
    sealed interface OrderError {
        data class UnknownCustomer(val id: String) : OrderError
        data class OutOfStock(val sku: String) : OrderError
        data object EmptyBasket : OrderError
    }

    data class Customer(val id: String, val email: String)

    private val customers = mapOf("c-1" to Customer("c-1", "ada@example.com"))
    private val stock = mutableMapOf("kettle" to 3, "toaster" to 0)

    private fun findCustomer(id: String): Effect<Customer, OrderError> =
        Effect.fromNullable(customers[id]) { OrderError.UnknownCustomer(id) }

    private fun reserve(sku: String): Effect<Int, OrderError> = Effect.defer {
        val left = stock.getValue(sku)
        if (left > 0) Effect.sync { stock[sku] = left - 1; left - 1 } else Effect.fail(OrderError.OutOfStock(sku))
    }

    private val runtime = EffectRuntime.create()

    @Test
    fun `an effect block binds effects`() {
        val placeOrder: Effect<String, OrderError> = effect {
            val customer = findCustomer("c-1").bind()
            val left = reserve("kettle").bind()
            "kettle for ${customer.email}, $left left"
        }

        assertEquals(Success("kettle for ada@example.com, 2 left"), runtime.runSync(placeOrder))
    }

    @Test
    fun `a failed bind ends the block`() {
        val placeOrder: Effect<String, OrderError> = effect {
            val customer = findCustomer("c-404").bind()
            reserve("kettle").bind()
            customer.email
        }

        assertEquals(Failure(OrderError.UnknownCustomer("c-404")), runtime.runSync(placeOrder))
        assertEquals(3, stock["kettle"])
    }

    @Test
    fun `bind on a result`() {
        fun quantity(text: String): Result<Int, OrderError> =
            text.toIntOrNull()?.let(::Success) ?: Failure(OrderError.EmptyBasket)

        val order: Effect<Int, OrderError> = effect {
            val wanted = quantity("2").bind()
            wanted * reserve("kettle").bind()
        }

        assertEquals(Success(4), runtime.runSync(order))
    }

    @Test
    fun `raise ensure and ensureNotNull`() {
        fun checkout(basket: List<String>, customerId: String?): Effect<String, OrderError> = effect {
            ensure(basket.isNotEmpty()) { OrderError.EmptyBasket }
            val id = ensureNotNull(customerId) { OrderError.UnknownCustomer("anonymous") }
            if (basket.contains("toaster")) raise(OrderError.OutOfStock("toaster"))
            "${basket.size} items for $id"
        }

        assertEquals(Failure(OrderError.EmptyBasket), runtime.runSync(checkout(emptyList(), "c-1")))
        assertEquals(Failure(OrderError.UnknownCustomer("anonymous")), runtime.runSync(checkout(listOf("kettle"), null)))
        assertEquals(Failure(OrderError.OutOfStock("toaster")), runtime.runSync(checkout(listOf("toaster"), "c-1")))
        assertEquals(Success("1 items for c-1"), runtime.runSync(checkout(listOf("kettle"), "c-1")))
    }

    context(_: Binder<OrderError>)
    private fun reserveAll(skus: List<String>): Int =
        skus.sumOf { sku -> reserve(sku).bind() }

    @Test
    fun `a helper binds into the caller's block`() {
        val order: Effect<Int, OrderError> = effect {
            findCustomer("c-1").bind()
            reserveAll(listOf("kettle", "kettle"))
        }

        assertEquals(Success(3), runtime.runSync(order))
    }

    @Test
    fun `an effect that is never bound never runs`() {
        val sent = AtomicInteger()
        fun sendReceipt(): Effect<Int, Nothing> = Effect.sync { sent.incrementAndGet() }

        val forgotten: Effect<String, Nothing> = effect {
            sendReceipt()
            "done"
        }

        assertEquals(Success("done"), runtime.runSync(forgotten))
        assertEquals(0, sent.get())
    }

    @Test
    fun `catching Throwable around a bind swallows the failure`() {
        val careful: Effect<String, OrderError> = effect {
            try {
                reserve("toaster").bind()
                "reserved"
            } catch (exception: Exception) {
                "never reached: ${exception.message}"
            }
        }
        val careless: Effect<String, OrderError> = effect {
            try {
                reserve("toaster").bind()
                "reserved"
            } catch (thrown: Throwable) {
                "swallowed"
            }
        }

        assertEquals(Failure(OrderError.OutOfStock("toaster")), runtime.runSync(careful))
        assertEquals(Success("swallowed"), runtime.runSync(careless))
    }

    @Test
    fun `two binds run one after the other`() {
        val log = CopyOnWriteArrayList<String>()
        fun step(name: String): Effect<Unit, Nothing> = Effect.sync { log.add("start $name"); log.add("end $name") }

        runtime.runSync(effect { step("email").bind(); step("sms").bind() })

        assertEquals(listOf("start email", "end email", "start sms", "end sms"), log)
    }

    @Test
    fun `nested blocks`() {
        val discount: Effect<Int, OrderError> = effect {
            val customer = findCustomer("c-1").bind()
            val percent = effect<Int, String> {
                ensure(customer.email.endsWith("@staff.example.com")) { "not staff" }
                10
            }.catch { Effect.success(0) }.bind()
            percent
        }

        assertEquals(Success(0), runtime.runSync(discount))
    }

    @Test
    fun `the binder is a dsl scope`() {
        val marked = Binder::class.java.isAnnotationPresent(BinderDsl::class.java)

        assertTrue(marked)
    }
}
