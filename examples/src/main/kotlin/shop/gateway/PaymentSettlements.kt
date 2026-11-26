package shop.gateway

import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.flatMap
import shop.PaymentId
import shop.PaymentStatus
import shop.PaymentWebhooks
import java.util.concurrent.ConcurrentHashMap

class PaymentSettlements : PaymentWebhooks {
    private val settlements = ConcurrentHashMap<PaymentId, Deferred<PaymentStatus, Nothing>>()

    fun receive(payment: PaymentId, status: PaymentStatus): Effect<Unit, Nothing> =
        settlementOf(payment).flatMap { it.succeed(status) }.asUnit()

    override fun settled(payment: PaymentId): Effect<PaymentStatus, Nothing> =
        settlementOf(payment).flatMap { it.await() }

    private fun settlementOf(payment: PaymentId): Effect<Deferred<PaymentStatus, Nothing>, Nothing> =
        Deferred.make<PaymentStatus, Nothing>().map { fresh -> settlements.putIfAbsent(payment, fresh) ?: fresh }
}
