package docs

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.durable.DeadMessage
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.durable.InMemoryQueueStore
import io.effectivelabs.effect.durable.LeaseExpired
import io.effectivelabs.effect.durable.QueueMessage
import io.effectivelabs.effect.durable.QueueStore
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DurableQueuesDocs {
    data class Email(val to: String, val subject: String) {
        fun encode(): String = "$to|$subject"

        companion object {
            fun decode(text: String): Email = text.split("|").let { (to, subject) -> Email(to, subject) }
        }
    }

    data object Bounced

    private val runtime = TestRuntime.create()
    private val sent = CopyOnWriteArrayList<Email>()
    private val mailer = { email: Email -> Effect.sync { sent += email } }

    private fun emails(settings: DurableQueue.Settings = DurableQueue.Settings()): DurableQueue<Email> =
        DurableQueue("emails", InMemoryQueueStore(), encode = Email::encode, decode = Email::decode, settings = settings)

    @Test
    fun `a queue on an in-memory store`() {
        val store: QueueStore = InMemoryQueueStore()
        val emails = DurableQueue("emails", store, encode = Email::encode, decode = Email::decode)

        runtime.runSync(emails.offer(Email("ada@example.com", "Your order has shipped")))
        val claimed = runtime.runSync(emails.process { email -> mailer(email) })

        assertEquals(Success(1), claimed)
        assertEquals(listOf(Email("ada@example.com", "Your order has shipped")), sent)
        assertEquals(Success(0), runtime.runSync(emails.size()))
    }

    @Test
    fun `an offer with an id is added once`() {
        val emails = emails()
        val welcome = Email("ada@example.com", "Welcome")

        val first = runtime.runSync(emails.offer(welcome, id = "welcome-ada"))
        val second = runtime.runSync(emails.offer(welcome, id = "welcome-ada"))

        assertEquals(Success(true), first)
        assertEquals(Success(false), second)
        assertEquals(Success(1), runtime.runSync(emails.size()))
    }

    @Test
    fun `an offer with a delay`() {
        val emails = emails()
        runtime.runSync(emails.offer(Email("ada@example.com", "How was your order?"), delay = 3.minutes))

        val early = runtime.runSync(emails.process(mailer))
        runtime.clock.adjust(3.minutes)
        val due = runtime.runSync(emails.process(mailer))

        assertEquals(Success(0), early)
        assertEquals(Success(1), due)
    }

    @Test
    fun `run as a forked worker`() {
        val emails = emails()
        runtime.runSync(emails.offer(Email("ada@example.com", "Receipt")))
        runtime.runSync(emails.offer(Email("bob@example.com", "Receipt")))

        val worker = effect<Unit, Nothing> {
            val done = Deferred.make<Unit, Nothing>().bind()
            val fiber = emails.run { email ->
                mailer(email).andThen(if (email.to == "bob@example.com") done.succeed(Unit) else Effect.unit)
            }.forkDaemon().bind()
            done.await().bind()
            fiber.interrupt().bind()
        }
        runtime.runSync(worker)

        assertEquals(listOf("ada@example.com", "bob@example.com"), sent.map { it.to })
    }

    @Test
    fun `settings of a queue`() {
        val settings = DurableQueue.Settings(
            lease = 1.minutes,
            maxAttempts = 3,
            backoff = { attempts -> 10.seconds * attempts },
            batch = 2,
            concurrency = Concurrency.bounded(2),
            poll = 5.seconds,
        )
        val emails = emails(settings)
        listOf("ada", "bob", "cy").forEach { name -> runtime.runSync(emails.offer(Email("$name@example.com", "Receipt"))) }

        assertEquals(Success(2), runtime.runSync(emails.process(mailer)))
        assertEquals(Success(1), runtime.runSync(emails.process(mailer)))
    }

    @Test
    fun `a typed failure returns the message after the backoff`() {
        val emails = emails(DurableQueue.Settings(maxAttempts = 2, backoff = { 1.minutes }))
        val bouncing = { _: Email -> Effect.fail(Bounced) }
        runtime.runSync(emails.offer(Email("ada@example.com", "Receipt"), id = "receipt-1"))

        runtime.runSync(emails.process(bouncing))
        val waiting = runtime.runSync(emails.process(bouncing))
        runtime.clock.adjust(1.minutes)
        runtime.runSync(emails.process(bouncing))

        assertEquals(Success(0), waiting)
        assertEquals(Success(0), runtime.runSync(emails.size()))
        assertEquals(Success(listOf(DeadMessage("receipt-1", "ada@example.com|Receipt", 2, "Bounced"))), runtime.runSync(emails.dead()))
    }

    @Test
    fun `a defect counts as a failed attempt`() {
        val emails = emails(DurableQueue.Settings(maxAttempts = 1))
        runtime.runSync(emails.offer(Email("ada@example.com", "Receipt")))

        runtime.runSync(emails.process { _ -> Effect.die(IllegalStateException("no template for Receipt")) })

        val buried = expectSuccess(runtime.runSync(emails.dead())).single()
        assertEquals("java.lang.IllegalStateException: no template for Receipt", buried.failure)
    }

    @Test
    fun `a handler that runs past its lease`() {
        val emails = emails(DurableQueue.Settings(lease = 30.seconds, maxAttempts = 1))
        runtime.runSync(emails.offer(Email("ada@example.com", "Receipt")))

        runtime.runSync(emails.process { _ -> Effect.never })

        val buried = expectSuccess(runtime.runSync(emails.dead())).single()
        assertTrue(buried.failure.startsWith(LeaseExpired::class.java.name))
        assertEquals(30.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `the store leases a message and counts its attempts`() {
        val store = InMemoryQueueStore()
        val nine = Instant.parse("2026-11-26T09:00:00Z")

        runtime.runSync(store.enqueue("emails", "m-1", "ada@example.com|Receipt", availableAt = nine))
        val first = runtime.runSync(store.claim("emails", now = nine, leaseUntil = nine.plusSeconds(30), limit = 10))
        val duringLease = runtime.runSync(store.claim("emails", now = nine.plusSeconds(29), leaseUntil = nine.plusSeconds(59), limit = 10))
        val afterLease = runtime.runSync(store.claim("emails", now = nine.plusSeconds(30), leaseUntil = nine.plusSeconds(60), limit = 10))

        assertEquals(Success(listOf(QueueMessage("m-1", "ada@example.com|Receipt", 1))), first)
        assertEquals(Success(emptyList()), duringLease)
        assertEquals(Success(listOf(QueueMessage("m-1", "ada@example.com|Receipt", 2))), afterLease)
    }

    @Test
    fun `an older attempt cannot complete the message`() {
        val store = InMemoryQueueStore()
        val nine = Instant.parse("2026-11-26T09:00:00Z")
        runtime.runSync(store.enqueue("emails", "m-1", "ada@example.com|Receipt", nine))
        runtime.runSync(store.claim("emails", nine, nine.plusSeconds(30), 10))
        runtime.runSync(store.claim("emails", nine.plusSeconds(30), nine.plusSeconds(60), 10))

        runtime.runSync(store.complete("emails", "m-1", attempt = 1))
        val afterStale = runtime.runSync(store.size("emails"))
        runtime.runSync(store.complete("emails", "m-1", attempt = 2))

        assertEquals(Success(1), afterStale)
        assertEquals(Success(0), runtime.runSync(store.size("emails")))
    }

    @Test
    fun `release and bury end a delivery`() {
        val store = InMemoryQueueStore()
        val nine = Instant.parse("2026-11-26T09:00:00Z")
        runtime.runSync(store.enqueue("emails", "m-1", "ada@example.com|Receipt", nine))
        runtime.runSync(store.claim("emails", nine, nine.plusSeconds(30), 10))

        runtime.runSync(store.release("emails", "m-1", attempt = 1, availableAt = nine.plusSeconds(60), failure = "Bounced"))
        val again = runtime.runSync(store.claim("emails", nine.plusSeconds(60), nine.plusSeconds(90), 10))
        runtime.runSync(store.bury("emails", "m-1", attempt = 2, failure = "Bounced"))

        assertEquals(Success(listOf(QueueMessage("m-1", "ada@example.com|Receipt", 2))), again)
        assertEquals(Success(listOf(DeadMessage("m-1", "ada@example.com|Receipt", 2, "Bounced"))), runtime.runSync(store.dead("emails")))
        assertEquals(Success(0), runtime.runSync(store.size("emails")))
    }
}
