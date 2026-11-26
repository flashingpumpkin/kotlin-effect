package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.catch
import io.effectivelabs.effect.catchCause
import io.effectivelabs.effect.catchDefect
import io.effectivelabs.effect.catchIf
import io.effectivelabs.effect.catchOnly
import io.effectivelabs.effect.combine
import io.effectivelabs.effect.firstSuccessOf
import io.effectivelabs.effect.match
import io.effectivelabs.effect.matchCause
import io.effectivelabs.effect.matchCauseEffect
import io.effectivelabs.effect.matchEffect
import io.effectivelabs.effect.tapBoth
import io.effectivelabs.effect.tapCause
import io.effectivelabs.effect.tapDefect
import io.effectivelabs.effect.tapError
import io.effectivelabs.effect.unsandbox
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ErrorsDocs {
    sealed interface PaymentError {
        data class Declined(val reason: String) : PaymentError
        data class CardExpired(val last4: String) : PaymentError
        data object GatewayDown : PaymentError
    }

    private val runtime = EffectRuntime.create()

    private val declined: Effect<String, PaymentError> = Effect.fail(PaymentError.Declined("insufficient funds"))
    private val gatewayBug: Effect<String, PaymentError> = Effect.die(IllegalStateException("gateway sent no body"))

    @Test
    fun `typed errors and defects`() {
        val typed = runtime.runSync(declined)

        assertEquals(Failure(PaymentError.Declined("insufficient funds")), typed)
        assertFailsWith<FiberFailure> { runtime.runSync(gatewayBug) }
    }

    @Test
    fun `catch recovers from a typed error`() {
        val retried: Effect<String, Nothing> = declined.catch { error -> Effect.success("queued after $error") }

        assertEquals(Success("queued after Declined(reason=insufficient funds)"), runtime.runSync(retried))
        assertFailsWith<FiberFailure> { runtime.runSync(gatewayBug.catch { Effect.success("never") }) }
    }

    @Test
    fun `catchIf recovers from matching errors`() {
        val down: Effect<String, PaymentError> = Effect.fail(PaymentError.GatewayDown)

        fun withFallback(payment: Effect<String, PaymentError>) =
            payment.catchIf({ it == PaymentError.GatewayDown }) { Effect.success("paid by the backup gateway") }

        assertEquals(Success("paid by the backup gateway"), runtime.runSync(withFallback(down)))
        assertEquals(Failure(PaymentError.Declined("insufficient funds")), runtime.runSync(withFallback(declined)))
    }

    @Test
    fun `catchOnly recovers from one subtype`() {
        val expired: Effect<String, PaymentError> = Effect.fail(PaymentError.CardExpired("4242"))

        val renewed = expired.catchOnly<String, PaymentError, PaymentError.CardExpired> { error ->
            Effect.success("asked to renew card ${error.last4}")
        }

        assertEquals(Success("asked to renew card 4242"), runtime.runSync(renewed))
    }

    @Test
    fun `catchCause sees the whole cause`() {
        val recovered: Effect<String, Nothing> = gatewayBug.catchCause { cause ->
            Effect.success("recovered from ${cause.defects.single().message}")
        }

        assertEquals(Success("recovered from gateway sent no body"), runtime.runSync(recovered))
    }

    @Test
    fun `catchDefect recovers from a defect`() {
        val recovered = gatewayBug.catchDefect { defect -> Effect.success("logged ${defect.message}") }

        assertEquals(Success("logged gateway sent no body"), runtime.runSync(recovered))
        assertEquals(Failure(PaymentError.Declined("insufficient funds")), runtime.runSync(declined.catchDefect { Effect.success("never") }))
    }

    @Test
    fun `match folds both sides into a value`() {
        val status: Effect<String, Nothing> = declined.match(onFailure = { "failed: $it" }, onSuccess = { "paid: $it" })

        assertEquals(Success("failed: Declined(reason=insufficient funds)"), runtime.runSync(status))
    }

    @Test
    fun `matchEffect continues with another effect`() {
        val next: Effect<String, String> = declined.matchEffect(
            onFailure = { Effect.fail("tell the customer") },
            onSuccess = { Effect.success("ship $it") },
        )

        assertEquals(Failure("tell the customer"), runtime.runSync(next))
    }

    @Test
    fun `matchCause and matchCauseEffect see defects too`() {
        val status: Effect<String, Nothing> = gatewayBug.matchCause(
            onFailure = { cause -> if (cause.hasDies()) "bug" else "declined" },
            onSuccess = { "paid" },
        )
        val alert: Effect<String, String> = gatewayBug.matchCauseEffect(
            onFailure = { cause -> Effect.fail("page on-call: ${cause.defects.single().message}") },
            onSuccess = { Effect.success(it) },
        )

        assertEquals(Success("bug"), runtime.runSync(status))
        assertEquals(Failure("page on-call: gateway sent no body"), runtime.runSync(alert))
    }

    @Test
    fun `result and exit move the outcome into the value`() {
        val asResult: Effect<Result<String, PaymentError>, Nothing> = declined.result()
        val asExit: Effect<Exit<String, PaymentError>, Nothing> = gatewayBug.exit()

        assertEquals(Success(Failure(PaymentError.Declined("insufficient funds"))), runtime.runSync(asResult))
        assertTrue(assertIs<Exit.Failure<PaymentError>>((runtime.runSync(asExit) as Success).value).cause.hasDies())
    }

    @Test
    fun `sandbox exposes the cause as the error`() {
        fun reportBugs(payment: Effect<String, PaymentError>): Effect<String, PaymentError> =
            payment.sandbox()
                .catch { cause -> if (cause.hasDies()) Effect.success("bug reported") else Effect.fail(cause) }
                .unsandbox()

        assertEquals(Success("bug reported"), runtime.runSync(reportBugs(gatewayBug)))
        assertEquals(Failure(PaymentError.Declined("insufficient funds")), runtime.runSync(reportBugs(declined)))
    }

    @Test
    fun `ignore discards the outcome`() {
        val bestEffort: Effect<Unit, Nothing> = declined.ignore()

        assertEquals(Success(Unit), runtime.runSync(bestEffort))
        assertFailsWith<FiberFailure> { runtime.runSync(gatewayBug.ignore()) }
    }

    @Test
    fun `orDie and orDieWith turn an error into a defect`() {
        val mustPay: Effect<String, Nothing> = declined.orDie()
        val mustPayWith: Effect<String, Nothing> = declined.orDieWith { IllegalStateException("card was checked: $it") }

        val first = assertFailsWith<FiberFailure> { runtime.runSync(mustPay) }
        val second = assertFailsWith<FiberFailure> { runtime.runSync(mustPayWith) }

        assertEquals("Effect failed with Declined(reason=insufficient funds)", first.cause?.message)
        assertEquals("card was checked: Declined(reason=insufficient funds)", second.cause?.message)
    }

    @Test
    fun `tapError and tapCause observe a failure`() {
        val log = CopyOnWriteArrayList<String>()

        val logged = declined
            .tapError { error -> Effect.sync { log.add("error $error") } }
            .tapCause { cause -> Effect.sync { log.add("cause with ${cause.reasons.size} reason") } }

        assertEquals(Failure(PaymentError.Declined("insufficient funds")), runtime.runSync(logged))
        assertEquals(listOf("error Declined(reason=insufficient funds)", "cause with 1 reason"), log)
    }

    @Test
    fun `tapDefect observes a defect`() {
        val log = CopyOnWriteArrayList<String>()

        val logged = gatewayBug.tapDefect { defect -> Effect.sync { log.add("defect ${defect.message}") } }

        assertFailsWith<FiberFailure> { runtime.runSync(logged) }
        assertEquals(listOf("defect gateway sent no body"), log)
    }

    @Test
    fun `tapBoth observes either side`() {
        val log = CopyOnWriteArrayList<String>()
        fun audited(payment: Effect<String, PaymentError>) = payment.tapBoth(
            onFailure = { error -> Effect.sync { log.add("failed $error") } },
            onSuccess = { id -> Effect.sync { log.add("paid $id") } },
        )

        runtime.runSync(audited(Effect.success("p-1")))
        runtime.runSync(audited(Effect.fail(PaymentError.GatewayDown)))

        assertEquals(listOf("paid p-1", "failed GatewayDown"), log)
    }

    @Test
    fun `firstSuccessOf tries each effect in turn`() {
        val primary: Effect<String, PaymentError> = Effect.fail(PaymentError.GatewayDown)
        val backup: Effect<String, PaymentError> = Effect.success("paid by backup")
        val manual: Effect<String, PaymentError> = Effect.success("paid by hand")

        val paid = Effect.firstSuccessOf(primary, backup, manual)

        assertEquals(Success("paid by backup"), runtime.runSync(paid))
    }

    @Test
    fun `a typed error beside a defect`() {
        val both: Effect<String, PaymentError> = Effect.failCause(
            Cause.fail(PaymentError.GatewayDown).combine(Cause.die(IllegalStateException("refund lost"))),
        )

        val recovered = both.catch { Effect.success("handled") }

        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(recovered) }
        assertEquals(2, thrown.failure.defects.size)
        assertEquals("Typed error alongside a defect: GatewayDown", thrown.failure.defects.first().message)
    }
}
