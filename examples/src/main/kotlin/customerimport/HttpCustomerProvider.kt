package customerimport

import dev.forkhandles.result4k.flatMap
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.and
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.retryWhile
import io.effectivelabs.effect.timeout
import org.jetbrains.exposed.v1.core.and
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class HttpCustomerProvider(private val client: HttpClient, private val baseUrl: String, private val patience: Duration) : CustomerProvider {
    private val backoff = Schedule.exponential(100.milliseconds) and Schedule.recurs(3)

    override fun pageCount(since: Instant): Effect<Int, ImportError> =
        get("/customers/pages?since=$since").flatMap { body -> read { body.trim().toInt() } }

    override fun page(since: Instant, number: Int): Effect<List<ProviderRecord>, ImportError> =
        get("/customers?since=$since&page=$number").flatMap { body -> read { records(body) } }

    private fun get(path: String): Effect<String, ImportError> =
        send(path).flatMap(::body)
            .timeout(patience) { ImportError.ProviderUnavailable }
            .retryWhile(backoff) { it is ImportError.ProviderUnavailable }

    private fun send(path: String): Effect<HttpResponse<String>, ImportError> =
        Effect.attempt({ ImportError.ProviderUnavailable }) {
            client.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).build(), HttpResponse.BodyHandlers.ofString())
        }

    private fun body(response: HttpResponse<String>): Effect<String, ImportError> = when (response.statusCode()) {
        200 -> Effect.success(response.body())
        429, in 500..599 -> Effect.fail(ImportError.ProviderUnavailable)
        else -> Effect.fail(ImportError.ProviderRefused(response.statusCode()))
    }

    private fun <A> read(parse: () -> A): Effect<A, ImportError> = Effect.attempt({ ImportError.UnreadableResponse }, parse)

    private fun records(body: String): List<ProviderRecord> = body.lines().filter { it.isNotBlank() }.map { line ->
        val (externalId, email, name, phone, updatedAt) = line.split('|')
        ProviderRecord(externalId, email, name, phone, Instant.parse(updatedAt))
    }
}
