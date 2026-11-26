package shop.web

import dev.forkhandles.result4k.map
import dev.forkhandles.result4k.recover
import io.effectivelabs.effect.EffectRuntime
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import shop.gateway.PaymentSettlements

@RestController
class PaymentWebhookController(private val settlements: PaymentSettlements, private val runtime: EffectRuntime) {
    @PostMapping("/webhooks/payments")
    fun settled(@RequestBody request: PaymentWebhookRequest): ResponseEntity<*> =
        request.toSettlement().map(::deliver).recover(InvalidRequest::toResponse)

    private fun deliver(settlement: PaymentSettled): ResponseEntity<*> {
        runtime.runSync(settlements.receive(settlement.payment, settlement.status))
        return ResponseEntity.accepted().build<Unit>()
    }
}
