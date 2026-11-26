package shop.web

import io.effectivelabs.effect.Effect
import org.slf4j.MDC
import shop.CheckoutError
import shop.CustomerId
import shop.FraudScreen
import shop.Money
import java.util.concurrent.CopyOnWriteArrayList

data class Screening(val mdc: Map<String, String>, val thread: Thread)

class MdcRecordingFraudScreen : FraudScreen {
    private val screenings = CopyOnWriteArrayList<Screening>()

    fun screenings(): List<Screening> = screenings.toList()

    override fun clear(customer: CustomerId, amount: Money): Effect<Unit, CheckoutError.FraudSuspected> =
        Effect.sync { screenings.add(Screening(MDC.getCopyOfContextMap().orEmpty(), Thread.currentThread())) }.asUnit()
}
