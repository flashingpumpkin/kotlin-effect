package accounthealth

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.test.TestRuntime
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AccountHealthTest {
    private val id = AccountId("acme")
    private val account = Account(id, seats = 50, renewsOn = LocalDate.of(2027, 1, 14))
    private val declining = List(7) { 30 } + List(7) { 15 }
    private val tickets = listOf(Ticket(Severity.Urgent), Ticket(Severity.High))
    private val answers = listOf(Survey(9), Survey(3), Survey(6), Survey(10))
    private val today = LocalDate.of(2026, 11, 25)
    private val expected = Assessment(Score(38), Band.Red, Signal.Trend, Action.OpenRenewalRisk(50))
    private val recorded = mutableListOf<Assessment>()
    private val raised = mutableListOf<String>()

    private fun runtime() = TestRuntime.create().also { it.clock.setTime(Instant.parse("2026-11-25T09:00:00Z")) }

    private fun useCase(activeUsers: List<Int>, reads: CountDownLatch = CountDownLatch(0)): AssessAccount {
        fun <A> together(value: A): Effect<A, Nothing> = Effect.sync {
            reads.countDown()
            check(reads.await(5, TimeUnit.SECONDS)) { "the reads did not overlap" }
            value
        }
        return AssessAccount(
            object : Accounts { override fun find(id: AccountId) = together(account) },
            object : Usage { override fun activeUsersByDay(id: AccountId) = together(activeUsers) },
            object : Helpdesk { override fun openTickets(id: AccountId) = together(tickets) },
            object : Surveys { override fun recent(id: AccountId) = together(answers) },
            object : Assessments { override fun record(id: AccountId, assessment: Assessment) = Effect.sync { recorded += assessment; Unit } },
            object : SuccessTeam {
                override fun openRenewalRisk(id: AccountId, daysToRenewal: Long, weakest: Signal) =
                    Effect.sync { raised += "renewal risk, $daysToRenewal days, $weakest"; Unit }
                override fun nudgeOwner(id: AccountId, weakest: Signal) = Effect.sync { raised += "nudge, $weakest"; Unit }
            },
        )
    }

    @Test
    fun `the core is tested with plain calls`() {
        assertEquals(Success(Score(30)), adoption(Uptake(seats = 50, lastWeek = List(7) { 15 })))
        assertEquals(Failure(HealthError.NoSeats), adoption(Uptake(seats = 0, lastWeek = List(7) { 15 })))
        assertEquals(Success(Score(25)), trend(declining))
        assertEquals(Failure(HealthError.NotEnoughUsage(10)), trend(List(10) { 20 }))
        assertEquals(Success(Score(55)), supportLoad(tickets))
        assertEquals(Success(Score(50)), sentiment(answers))
        assertEquals(Success(Action.NudgeOwner), nextAction(Outlook(Band.Red, today.plusDays(200), today)))
    }

    @Test
    fun `the plan runs on a value with no ports`() {
        val loaded = Loaded(account, declining, tickets, answers, today)

        assertEquals(Success(expected), runtime().runSync(accountHealth(loaded)))
    }

    @Test
    fun `the shell reads together, computes and carries out the decision`() {
        val result = runtime().runSync(useCase(declining, reads = CountDownLatch(4)).handle(id))

        assertEquals(Success(expected), result)
        assertEquals(listOf(expected), recorded)
        assertEquals(listOf("renewal risk, 50 days, Trend"), raised)
    }

    @Test
    fun `a failed step writes nothing`() {
        val result = runtime().runSync(useCase(List(10) { 20 }).handle(id))

        assertEquals(Failure(HealthError.NotEnoughUsage(10)), result)
        assertEquals(emptyList(), recorded)
        assertEquals(emptyList(), raised)
    }

    @Test
    fun `two failing steps in one phase report one of the two errors`() {
        val loaded = Loaded(account.copy(seats = 0), List(10) { 20 }, tickets, answers, today)
        val runtime = runtime()

        val seen = (1..200).map { runtime.runSync(accountHealth(loaded)) }.toSet()

        assertTrue(seen.all { it == Failure(HealthError.NoSeats) || it == Failure(HealthError.NotEnoughUsage(10)) }, "saw $seen")
    }
}
