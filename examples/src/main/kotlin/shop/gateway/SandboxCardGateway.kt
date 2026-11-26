package shop.gateway

import shop.CustomerId
import shop.DeclineReason
import shop.Money
import shop.OrderId
import shop.PaymentId
import shop.PaymentStatus

@JvmInline value class Attempts(val count: Int)

sealed interface CardScript {
    fun afterAttempt(): CardScript

    data object Approves : CardScript {
        override fun afterAttempt(): CardScript = this
    }

    data class Declines(val reason: DeclineReason) : CardScript {
        override fun afterAttempt(): CardScript = this
    }

    data class Unavailable(val remaining: Attempts) : CardScript {
        override fun afterAttempt(): CardScript =
            if (remaining.count > 1) Unavailable(Attempts(remaining.count - 1)) else Approves
    }
}

class SandboxCardGateway : CardGateway {
    private val lock = Any()
    private val scripts = HashMap<CustomerId, CardScript>()
    private val chargesByOrder = HashMap<OrderId, PaymentId>()
    private val payers = HashMap<PaymentId, CustomerId>()
    private val statuses = HashMap<PaymentId, PaymentStatus>()

    fun script(customer: CustomerId, script: CardScript) {
        synchronized(lock) { scripts[customer] = script }
    }

    fun settle(payment: PaymentId, status: PaymentStatus) {
        synchronized(lock) { statuses[payment] = status }
    }

    fun chargesTaken(): Int = synchronized(lock) { chargesByOrder.size }

    override fun charge(reference: OrderId, customer: CustomerId, amount: Money): PaymentId = synchronized(lock) {
        chargesByOrder.getOrElse(reference) {
            when (val script = play(customer)) {
                CardScript.Approves -> issue(reference, customer)
                is CardScript.Declines -> throw CardGatewayException.Declined(script.reason)
                is CardScript.Unavailable -> throw CardGatewayException.Unavailable()
            }
        }
    }

    override fun refund(payment: PaymentId, amount: Money) {
        synchronized(lock) {
            when (play(payers.getValue(payment))) {
                CardScript.Approves, is CardScript.Declines -> Unit
                is CardScript.Unavailable -> throw CardGatewayException.Unavailable()
            }
        }
    }

    override fun status(payment: PaymentId): PaymentStatus = synchronized(lock) {
        when (play(payers.getValue(payment))) {
            CardScript.Approves, is CardScript.Declines -> statuses.getValue(payment)
            is CardScript.Unavailable -> throw CardGatewayException.Unavailable()
        }
    }

    private fun play(customer: CustomerId): CardScript {
        val script = scripts.getOrDefault(customer, CardScript.Approves)
        scripts[customer] = script.afterAttempt()
        return script
    }

    private fun issue(reference: OrderId, customer: CustomerId): PaymentId {
        val payment = PaymentId("pay_${chargesByOrder.size + 1}")
        chargesByOrder[reference] = payment
        payers[payment] = customer
        statuses[payment] = PaymentStatus.Pending
        return payment
    }
}
