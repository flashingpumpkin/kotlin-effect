package shop.web

import com.jayway.jsonpath.JsonPath
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.test.TestRuntime
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import shop.CustomerId
import shop.DeclineReason
import shop.gateway.Attempts
import shop.gateway.CardScript
import shop.StarterRange
import shop.exposed.ExposedInventory
import shop.gateway.SandboxCardGateway
import kotlin.test.assertEquals

@SpringBootTest
@AutoConfigureMockMvc
@Import(CheckoutApiTest.VirtualTime::class)
class CheckoutApiTest @Autowired constructor(
    private val mvc: MockMvc,
    private val inventory: ExposedInventory,
    private val gateway: SandboxCardGateway,
    private val runtime: EffectRuntime,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class VirtualTime {
        @Bean
        fun virtualTimeRuntime(): EffectRuntime = TestRuntime.create()
    }

    @Test
    fun `places an order and answers 201 with its id`() {
        val response = placeOrder("cus_placed", "tea", 1)

        val id = JsonPath.read<String>(response.contentAsString, "$.id")
        assertEquals(201, response.status)
        assertEquals("/orders/$id", response.getHeader("Location"))
    }

    @Test
    fun `answers 422 for an unknown sku`() {
        assertEquals(422, placeOrder("cus_unknown_sku", "samovar", 1).status)
    }

    @Test
    fun `answers 409 when stock runs out`() {
        assertEquals(409, placeOrder("cus_greedy", "teapot", 6).status)
    }

    @Test
    fun `answers 402 for a declined card and puts the held stock back`() {
        gateway.script(CustomerId("cus_declined"), CardScript.Declines(DeclineReason.InsufficientFunds))
        val before = runtime.runSync(inventory.available(StarterRange.Coffee.sku))

        val response = placeOrder("cus_declined", "coffee", 2)

        assertEquals(402, response.status)
        assertEquals(before, runtime.runSync(inventory.available(StarterRange.Coffee.sku)))
    }

    @Test
    fun `answers 503 when a provider outage outlasts the retries`() {
        gateway.script(CustomerId("cus_outage"), CardScript.Unavailable(Attempts(10)))

        assertEquals(503, placeOrder("cus_outage", "tea", 1).status)
    }

    @Test
    fun `answers 403 for a blocked customer`() {
        assertEquals(403, placeOrder("cus_mallory", "tea", 1).status)
    }

    @Test
    fun `answers 400 for a malformed basket`() {
        assertEquals(400, placeOrder("cus bad", "tea", 0).status)
    }

    @Test
    fun `shows a placed order with 200`() {
        val id = JsonPath.read<String>(placeOrder("cus_show", "tea", 2).contentAsString, "$.id")

        val response = mvc.get("/orders/$id").andReturn().response

        assertEquals(200, response.status)
        assertEquals("Paid", JsonPath.read<String>(response.contentAsString, "$.state"))
        assertEquals(900, JsonPath.read<Int>(response.contentAsString, "$.charged"))
    }

    @Test
    fun `answers 404 when showing an unknown order`() {
        assertEquals(404, mvc.get("/orders/ord_nowhere").andReturn().response.status)
    }

    @Test
    fun `accepts a payment webhook with 202`() {
        val payment = JsonPath.read<String>(placeOrder("cus_webhook", "tea", 1).contentAsString, "$.payment")

        assertEquals(202, webhook(payment, "Settled").status)
    }

    @Test
    fun `answers 400 for a webhook with an unknown settlement`() {
        assertEquals(400, webhook("pay_1", "Pending").status)
    }

    @Test
    fun `refunds a paid order with 200`() {
        val id = JsonPath.read<String>(placeOrder("cus_refund", "tea", 1).contentAsString, "$.id")

        val response = refund(id)

        assertEquals(200, response.status)
        assertEquals("Refunded", JsonPath.read<String>(response.contentAsString, "$.state"))
    }

    @Test
    fun `answers 404 when refunding an unknown order`() {
        assertEquals(404, refund("ord_missing").status)
    }

    @Test
    fun `answers 409 when refunding the same order twice`() {
        val id = JsonPath.read<String>(placeOrder("cus_twice", "tea", 1).contentAsString, "$.id")
        refund(id)

        assertEquals(409, refund(id).status)
    }

    private fun placeOrder(customer: String, sku: String, quantity: Int): MockHttpServletResponse =
        mvc.post("/orders") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"customer":"$customer","lines":[{"sku":"$sku","quantity":$quantity}]}"""
        }.andReturn().response

    private fun webhook(payment: String, status: String): MockHttpServletResponse =
        mvc.post("/webhooks/payments") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment":"$payment","status":"$status"}"""
        }.andReturn().response

    private fun refund(id: String): MockHttpServletResponse = mvc.post("/orders/$id/refund").andReturn().response
}
