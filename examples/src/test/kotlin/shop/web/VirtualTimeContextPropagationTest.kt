package shop.web

import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.spring.ContextPropagatingFiberExecutor
import io.effectivelabs.effect.spring.FiberContextPropagator
import org.springframework.beans.factory.ObjectProvider
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.test.TestRuntime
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

@SpringBootTest
@AutoConfigureMockMvc
@Import(VirtualTimeContextPropagationTest.VirtualTimeAndRecordingFraud::class)
class VirtualTimeContextPropagationTest @Autowired constructor(
    private val mvc: MockMvc,
    private val fraud: MdcRecordingFraudScreen,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class VirtualTimeAndRecordingFraud {
        @Bean
        fun virtualTimeRuntime(propagators: ObjectProvider<FiberContextPropagator>): EffectRuntime = TestRuntime.create(
            executor = ContextPropagatingFiberExecutor(FiberExecutor.virtualThreads(), propagators.orderedStream().toList()),
        )

        @Bean
        @Primary
        fun mdcRecordingFraudScreen(): MdcRecordingFraudScreen = MdcRecordingFraudScreen()
    }

    @Test
    fun `the MDC reaches forked branches when the test context supplies a virtual-time runtime`() {
        mvc.post("/orders") {
            contentType = MediaType.APPLICATION_JSON
            header(CorrelationIdFilter.HEADER, "corr-virtual")
            content = """{"customer":"cus_traced","lines":[{"sku":"tea","quantity":1}]}"""
        }.andReturn()

        assertEquals("corr-virtual", fraud.screenings().single().mdc[CorrelationIdFilter.MDC_KEY])
    }
}
