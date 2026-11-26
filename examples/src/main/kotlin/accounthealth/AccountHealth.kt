package accounthealth

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.all
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.flatMap
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

@JvmInline value class AccountId(val value: String)
@JvmInline value class Score(val value: Int)

enum class Severity { Low, High, Urgent }
enum class Signal { Adoption, Trend, Support, Sentiment }
enum class Band { Green, Amber, Red }

data class Account(val id: AccountId, val seats: Int, val renewsOn: LocalDate)
data class Ticket(val severity: Severity)
data class Survey(val rating: Int)

sealed interface Action {
    data object Nothing : Action
    data object NudgeOwner : Action
    data class OpenRenewalRisk(val daysToRenewal: Long) : Action
}

sealed interface HealthError {
    data object NoSeats : HealthError
    data class NotEnoughUsage(val days: Int) : HealthError
}

data class Uptake(val seats: Int, val lastWeek: List<Int>)
data class Signals(val adoption: Score, val trend: Score, val support: Score, val sentiment: Score)
data class Outlook(val band: Band, val renewsOn: LocalDate, val today: LocalDate)

fun adoption(uptake: Uptake): Result<Score, HealthError> =
    if (uptake.seats == 0) Failure(HealthError.NoSeats)
    else Success(Score((uptake.lastWeek.average() * 100 / uptake.seats).toInt().coerceAtMost(100)))

fun trend(activeUsersByDay: List<Int>): Result<Score, HealthError> {
    if (activeUsersByDay.size < 14) return Failure(HealthError.NotEnoughUsage(activeUsersByDay.size))
    val recent = activeUsersByDay.takeLast(7).sum()
    val before = activeUsersByDay.takeLast(14).take(7).sum()
    return Success(Score(if (before == 0) 50 else (50 + 50 * (recent - before) / before).coerceIn(0, 100)))
}

fun supportLoad(tickets: List<Ticket>): Result<Score, Nothing> =
    Success(Score((100 - tickets.sumOf { it.severity.cost }).coerceAtLeast(0)))

private val Severity.cost: Int
    get() = when (this) {
        Severity.Low -> 5
        Severity.High -> 15
        Severity.Urgent -> 30
    }

fun sentiment(surveys: List<Survey>): Result<Score, Nothing> =
    if (surveys.isEmpty()) Success(Score(50))
    else Success(Score(50 + 50 * (surveys.count { it.rating >= 9 } - surveys.count { it.rating <= 6 }) / surveys.size))

fun health(signals: Signals): Result<Score, Nothing> =
    Success(Score((signals.adoption.value * 40 + signals.trend.value * 20 + signals.support.value * 25 + signals.sentiment.value * 15) / 100))

fun weakest(signals: Signals): Result<Signal, Nothing> = Success(
    mapOf(
        Signal.Adoption to signals.adoption, Signal.Trend to signals.trend,
        Signal.Support to signals.support, Signal.Sentiment to signals.sentiment,
    ).minBy { it.value.value }.key,
)

fun band(score: Score): Band = when {
    score.value >= 70 -> Band.Green
    score.value >= 40 -> Band.Amber
    else -> Band.Red
}

fun nextAction(outlook: Outlook): Result<Action, Nothing> {
    val daysToRenewal = ChronoUnit.DAYS.between(outlook.today, outlook.renewsOn)
    return Success(
        when {
            outlook.band == Band.Red && daysToRenewal <= 90 -> Action.OpenRenewalRisk(daysToRenewal)
            outlook.band == Band.Green -> Action.Nothing
            else -> Action.NudgeOwner
        },
    )
}

fun <S, In, Out, E> step(read: (S) -> In, compute: (In) -> Result<Out, E>): (S) -> Effect<Out, E> =
    { state -> Effect.defer { Effect.fromResult(compute(read(state))) } }

data class Loaded(val account: Account, val activeUsersByDay: List<Int>, val tickets: List<Ticket>, val surveys: List<Survey>, val today: LocalDate)
data class Measured(val signals: Signals, val renewsOn: LocalDate, val today: LocalDate)
data class Scored(val signals: Signals, val score: Score, val renewsOn: LocalDate, val today: LocalDate)
data class Assessment(val score: Score, val band: Band, val weakest: Signal, val action: Action)

private val adoptionSignal = step({ s: Loaded -> Uptake(s.account.seats, s.activeUsersByDay.takeLast(7)) }, ::adoption)
private val trendSignal = step({ s: Loaded -> s.activeUsersByDay }, ::trend)
private val supportSignal = step({ s: Loaded -> s.tickets }, ::supportLoad)
private val sentimentSignal = step({ s: Loaded -> s.surveys }, ::sentiment)
private val overall = step({ s: Measured -> s.signals }, ::health)
private val weakestSignal = step({ s: Scored -> s.signals }, ::weakest)
private val action = step({ s: Scored -> Outlook(band(s.score), s.renewsOn, s.today) }, ::nextAction)

fun measure(loaded: Loaded): Effect<Measured, HealthError> =
    Effect.all(adoptionSignal(loaded), trendSignal(loaded), supportSignal(loaded), sentimentSignal(loaded), Concurrency.Unbounded) {
            adoption, trend, support, sentiment ->
        Measured(Signals(adoption, trend, support, sentiment), loaded.account.renewsOn, loaded.today)
    }

fun score(measured: Measured): Effect<Scored, HealthError> =
    overall(measured).map { Scored(measured.signals, it, measured.renewsOn, measured.today) }

fun advise(scored: Scored): Effect<Assessment, HealthError> =
    Effect.all(weakestSignal(scored), action(scored), Concurrency.Unbounded) { weakest, action ->
        Assessment(scored.score, band(scored.score), weakest, action)
    }

fun accountHealth(loaded: Loaded): Effect<Assessment, HealthError> = measure(loaded).flatMap(::score).flatMap(::advise)

interface Accounts { fun find(id: AccountId): Effect<Account, Nothing> }
interface Usage { fun activeUsersByDay(id: AccountId): Effect<List<Int>, Nothing> }
interface Helpdesk { fun openTickets(id: AccountId): Effect<List<Ticket>, Nothing> }
interface Surveys { fun recent(id: AccountId): Effect<List<Survey>, Nothing> }
interface Assessments { fun record(id: AccountId, assessment: Assessment): Effect<Unit, Nothing> }
interface SuccessTeam {
    fun openRenewalRisk(id: AccountId, daysToRenewal: Long, weakest: Signal): Effect<Unit, Nothing>
    fun nudgeOwner(id: AccountId, weakest: Signal): Effect<Unit, Nothing>
}

class AssessAccount(
    private val accounts: Accounts,
    private val usage: Usage,
    private val helpdesk: Helpdesk,
    private val surveys: Surveys,
    private val assessments: Assessments,
    private val successTeam: SuccessTeam,
) {
    fun handle(id: AccountId): Effect<Assessment, HealthError> = effect {
        val today = Effect.now().bind().atZone(ZoneOffset.UTC).toLocalDate()
        val loaded = Effect.all(
            accounts.find(id), usage.activeUsersByDay(id), helpdesk.openTickets(id), surveys.recent(id),
            Concurrency.Unbounded,
        ) { account, activeUsers, tickets, answers -> Loaded(account, activeUsers, tickets, answers, today) }.bind()

        val assessment = accountHealth(loaded).bind()

        assessments.record(id, assessment).bind()
        when (val action = assessment.action) {
            is Action.OpenRenewalRisk -> successTeam.openRenewalRisk(id, action.daysToRenewal, assessment.weakest).bind()
            Action.NudgeOwner -> successTeam.nudgeOwner(id, assessment.weakest).bind()
            Action.Nothing -> Unit
        }
        assessment
    }
}
