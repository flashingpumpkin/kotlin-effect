package shop.web

import com.jayway.jsonpath.JsonPath
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.EffectRuntime
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import shop.PaymentId
import shop.PaymentStatus
import shop.Payments
import kotlin.test.assertEquals

@SpringBootTest
@AutoConfigureMockMvc
class PaymentWebhookTest @Autowired constructor(
    private val mvc: MockMvc,
    private val payments: Payments,
    private val runtime: EffectRuntime,
) {
    @Test
    fun `a payment webhook completes the fiber waiting for that payment to settle`() {
        val placed = mvc.post("/orders") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"customer":"cus_settling","lines":[{"sku":"tea","quantity":1}]}"""
        }.andReturn().response
        val payment = JsonPath.read<String>(placed.contentAsString, "$.payment")
        val waiting = runtime.runFork(payments.settlement(PaymentId(payment)))

        val delivered = mvc.post("/webhooks/payments") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment":"$payment","status":"Settled"}"""
        }.andReturn().response

        assertEquals(202, delivered.status)
        assertEquals(Success(PaymentStatus.Settled), runtime.runSync(waiting.join()))
    }
}
