package shop.web

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

@SpringBootTest
@AutoConfigureMockMvc
@Import(ContextPropagationTest.RecordingFraud::class)
class ContextPropagationTest @Autowired constructor(
    private val mvc: MockMvc,
    private val fraud: MdcRecordingFraudScreen,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class RecordingFraud {
        @Bean
        @Primary
        fun mdcRecordingFraudScreen(): MdcRecordingFraudScreen = MdcRecordingFraudScreen()
    }

    @Test
    fun `the correlation id the request filter puts in the MDC reaches the concurrently forked fraud screening`() {
        val response = mvc.post("/orders") {
            contentType = MediaType.APPLICATION_JSON
            header(CorrelationIdFilter.HEADER, "corr-7f3a")
            content = """{"customer":"cus_traced","lines":[{"sku":"tea","quantity":1}]}"""
        }.andReturn().response

        val screening = fraud.screenings().single()
        assertEquals(201, response.status)
        assertEquals("corr-7f3a", screening.mdc[CorrelationIdFilter.MDC_KEY])
        assertNotSame(Thread.currentThread(), screening.thread)
    }
}
