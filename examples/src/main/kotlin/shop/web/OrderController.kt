package shop.web

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import dev.forkhandles.result4k.recover
import io.effectivelabs.effect.EffectRuntime
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import shop.OrderId
import shop.OrderIds
import shop.Orders
import shop.PlaceOrder
import shop.PlaceOrderCommand
import shop.RefundOrder

@RestController
@RequestMapping("/orders")
class OrderController(
    private val placeOrder: PlaceOrder,
    private val refundOrder: RefundOrder,
    private val orders: Orders,
    private val orderIds: OrderIds,
    private val runtime: EffectRuntime,
) {
    @PostMapping
    fun place(@RequestBody request: PlaceOrderRequest): ResponseEntity<*> =
        request.toCommand(orderIds.next()).map(::placing).recover(InvalidRequest::toResponse)

    @GetMapping("/{id}")
    fun show(@PathVariable id: String): ResponseEntity<*> =
        parseOrderId(id).map(::showing).recover(InvalidRequest::toResponse)

    @PostMapping("/{id}/refund")
    fun refund(@PathVariable id: String): ResponseEntity<*> =
        parseOrderId(id).map(::refunding).recover(InvalidRequest::toResponse)

    private fun placing(command: PlaceOrderCommand): ResponseEntity<*> =
        when (val result = runtime.runSync(placeOrder.handle(command))) {
            is Success -> placed(result.value)
            is Failure -> result.reason.toResponse()
        }

    private fun showing(id: OrderId): ResponseEntity<*> =
        when (val result = runtime.runSync(orders.find(id))) {
            is Success -> ResponseEntity.ok(OrderResponse.from(result.value))
            is Failure -> result.reason.toResponse()
        }

    private fun refunding(id: OrderId): ResponseEntity<*> =
        when (val result = runtime.runSync(refundOrder.handle(id))) {
            is Success -> refunded(result.value)
            is Failure -> result.reason.toResponse()
        }
}
