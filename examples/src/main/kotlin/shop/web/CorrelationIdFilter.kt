package shop.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

@JvmInline value class CorrelationId(val value: String) {
    companion object {
        private val WELL_FORMED = Regex("[A-Za-z0-9_-]{1,64}")

        fun fromHeader(header: String): CorrelationId =
            if (WELL_FORMED.matches(header)) CorrelationId(header) else CorrelationId(UUID.randomUUID().toString())
    }
}

@Component
class CorrelationIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val correlation = CorrelationId.fromHeader(request.getHeader(HEADER).orEmpty())
        response.setHeader(HEADER, correlation.value)
        MDC.putCloseable(MDC_KEY, correlation.value).use { chain.doFilter(request, response) }
    }

    companion object {
        const val HEADER = "X-Correlation-Id"
        const val MDC_KEY = "correlationId"
    }
}
