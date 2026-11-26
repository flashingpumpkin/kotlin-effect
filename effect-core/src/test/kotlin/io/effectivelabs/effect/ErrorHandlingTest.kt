package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ErrorHandlingTest {
    private val runtime = EffectRuntime.create()

    private fun <A, E> causeOf(exit: Exit<A, E>): Cause<E> = assertIs<Exit.Failure<E>>(exit).cause

    private sealed interface Problem {
        data class Missing(val key: String) : Problem

        data class Invalid(val reason: String) : Problem
    }

    @Test
    fun `catch recovers from a typed failure`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Success(3), runtime.runSync(failing.catch { error -> Effect.success(error.length) }))
    }

    @Test
    fun `catch does not call its handler on success`() {
        val calls = AtomicInteger()
        val ok: Effect<Int, String> = Effect.success(1)
        assertEquals(Success(1), runtime.runSync(ok.catch { Effect.success(calls.incrementAndGet()) }))
        assertEquals(0, calls.get())
    }

    @Test
    fun `catch can change the error type`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        val retyped: Effect<Int, Int> = failing.catch { error -> Effect.fail(error.length) }
        assertEquals(Failure(3), runtime.runSync(retyped))
    }

    @Test
    fun `catch never sees a defect`() {
        val boom = IllegalStateException("bug")
        val calls = AtomicInteger()
        val dying: Effect<Int, String> = Effect.die(boom)
        val exit = runtime.runExit(dying.catch { Effect.success(calls.incrementAndGet()) })
        assertEquals(Cause.die(boom), causeOf(exit))
        assertEquals(0, calls.get())
    }

    @Test
    fun `catch never sees an interruption`() {
        val calls = AtomicInteger()
        val interrupted: Effect<Int, String> = Effect.failCause(Cause.interrupt(FiberId("#other")))
        val exit = runtime.runExit(interrupted.catch { Effect.success(calls.incrementAndGet()) })
        assertTrue(causeOf(exit).hasInterruptsOnly())
        assertEquals(0, calls.get())
    }

    @Test
    fun `catch recovers a typed failure that sits beside an interruption`() {
        val cause = Cause.fail("bad").combine(Cause.interrupt(FiberId("#other")))
        assertEquals(Success("recovered bad"), runtime.runSync(Effect.failCause(cause).catch { Effect.success("recovered $it") }))
    }

    @Test
    fun `a throw inside a catch handler is a defect`() {
        val handlerBug = IllegalStateException("handler bug")
        val failing: Effect<Int, String> = Effect.fail("bad")
        val program: Effect<Int, String> = failing.catch { throw handlerBug }
        assertEquals(Cause.die(handlerBug), causeOf(runtime.runExit(program)))
    }

    @Test
    fun `a cause holding both a typed failure and a defect is not recoverable by catch`() {
        val boom = IllegalStateException("bug")
        val calls = AtomicInteger()
        val mixed: Effect<Int, String> = Effect.failCause(Cause.fail("bad").combine(Cause.die(boom)))
        val exit = runtime.runExit(mixed.catch { Effect.success(calls.incrementAndGet()) })
        assertEquals(0, calls.get())
        assertTrue(causeOf(exit).hasDies())
        assertContains(causeOf(exit).defects, boom)
    }

    @Test
    fun `typed recovery on a cause with a defect turns the typed error into a defect instead of dropping it`() {
        val boom = IllegalStateException("bug")
        val mixed: Effect<Int, String> = Effect.failCause(Cause.fail("bad").combine(Cause.die(boom)))
        val cause = causeOf(runtime.runExit(mixed.result()))
        assertEquals(2, cause.defects.size, "cause was $cause")
        assertContains(cause.defects, boom)
    }

    @Test
    fun `tapError leaves a cause that holds a defect exactly as it was`() {
        val boom = IllegalStateException("bug")
        val mixedCause = Cause.fail("bad").combine(Cause.die(boom))
        val calls = AtomicInteger()
        val mixed: Effect<Int, String> = Effect.failCause(mixedCause)
        val exit = runtime.runExit(mixed.tapError { Effect.sync { calls.incrementAndGet() } })
        assertEquals(0, calls.get())
        assertEquals(Exit.Failure(mixedCause), exit)
    }

    @Test
    fun `catchIf and catchOnly leave a cause that holds a defect exactly as it was`() {
        val boom = IllegalStateException("bug")
        val mixedCause: Cause<Problem> = Cause.fail<Problem>(Problem.Missing("k")).combine(Cause.die(boom))
        val mixed: Effect<String, Problem> = Effect.failCause(mixedCause)
        assertEquals(Exit.Failure(mixedCause), runtime.runExit(mixed.catchIf({ true }) { Effect.success("recovered") }))
        assertEquals(Exit.Failure(mixedCause), runtime.runExit(mixed.catchOnly { _: Problem.Missing -> Effect.success("recovered") }))
    }

    @Test
    fun `catchIf recovers only errors that match the predicate`() {
        val program = { error: String -> Effect.fail(error).catchIf({ it.startsWith("retryable") }) { Effect.success("recovered from $it") } }
        assertEquals(Success("recovered from retryable timeout"), runtime.runSync(program("retryable timeout")))
        assertEquals(Failure("fatal"), runtime.runSync(program("fatal")))
    }

    @Test
    fun `catchOnly recovers the named subtype of a sealed error and keeps the others`() {
        val missing: Effect<String, Problem> = Effect.fail(Problem.Missing("user"))
        val invalid: Effect<String, Problem> = Effect.fail(Problem.Invalid("format"))
        val recover = { program: Effect<String, Problem> -> program.catchOnly { e: Problem.Missing -> Effect.success("default ${e.key}") } }
        assertEquals(Success("default user"), runtime.runSync(recover(missing)))
        assertEquals(Failure(Problem.Invalid("format")), runtime.runSync(recover(invalid)))
    }

    @Test
    fun `catchOnly keeps the full error type`() {
        val missing: Effect<String, Problem> = Effect.fail(Problem.Missing("user"))
        val stillProblem: Effect<String, Problem> = missing.catchOnly { e: Problem.Missing -> Effect.fail(Problem.Invalid("no ${e.key}")) }
        assertEquals(Failure(Problem.Invalid("no user")), runtime.runSync(stillProblem))
    }

    @Test
    fun `catchCause sees a typed failure, a defect and an interruption`() {
        val boom = IllegalStateException("bug")
        val causes: List<Cause<String>> = listOf(Cause.fail("bad"), Cause.die(boom), Cause.interrupt(FiberId("#other")))
        causes.forEach { cause ->
            val seen = AtomicReference<Cause<String>>()
            val program: Effect<String, Nothing> = Effect.failCause(cause).catchCause { seenCause -> seen.set(seenCause); Effect.success("recovered") }
            assertEquals(Success("recovered"), runtime.runSync(program))
            assertEquals(cause, seen.get())
        }
    }

    @Test
    fun `catchDefect recovers a defect and lets a typed failure through`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<String, String> = Effect.die(boom)
        val failing: Effect<String, String> = Effect.fail("bad")
        assertEquals(Success("recovered bug"), runtime.runSync(dying.catchDefect { Effect.success("recovered ${it.message}") }))
        assertEquals(Failure("bad"), runtime.runSync(failing.catchDefect { Effect.success("recovered") }))
    }

    @Test
    fun `catchDefect lets an interruption through`() {
        val interrupted: Effect<String, String> = Effect.failCause(Cause.interrupt(FiberId("#other")))
        val exit = runtime.runExit(interrupted.catchDefect { Effect.success("recovered") })
        assertTrue(causeOf(exit).hasInterruptsOnly())
    }

    @Test
    fun `sandbox exposes the whole cause as the typed error`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure(Cause.die(boom)), runtime.runSync(dying.sandbox()))
        assertEquals(Failure(Cause.fail("bad")), runtime.runSync(failing.sandbox()))
    }

    @Test
    fun `sandbox then unsandbox gives back the original outcome`() {
        val boom = IllegalStateException("bug")
        val programs: List<Effect<Int, String>> = listOf(
            Effect.success(1),
            Effect.fail("bad"),
            Effect.die(boom),
            Effect.failCause(Cause.interrupt(FiberId("#other"))),
            Effect.failCause(Cause.fail("bad").combine(Cause.die(boom))),
        )
        programs.forEach { program -> assertEquals(runtime.runExit(program), runtime.runExit(program.sandbox().unsandbox())) }
    }

    @Test
    fun `a defect can be recovered between sandbox and unsandbox`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        val program = dying.sandbox().catch { cause -> if (cause.hasDies()) Effect.success(0) else Effect.failCause(Cause.fail(cause)) }.unsandbox()
        assertEquals(Success(0), runtime.runSync(program))
    }

    @Test
    fun `match folds both typed outcomes into a success`() {
        val ok: Effect<Int, String> = Effect.success(2)
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Success("value 2"), runtime.runSync(ok.match({ "error $it" }, { "value $it" })))
        assertEquals(Success("error bad"), runtime.runSync(bad.match({ "error $it" }, { "value $it" })))
    }

    @Test
    fun `match lets a defect through`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.match({ "error" }, { "value" }))))
    }

    @Test
    fun `matchEffect runs the effect for the outcome and keeps its failure`() {
        val ok: Effect<Int, String> = Effect.success(2)
        val bad: Effect<Int, String> = Effect.fail("bad")
        val fold = { program: Effect<Int, String> -> program.matchEffect({ Effect.fail(it.length) }, { Effect.success(it * 10) }) }
        assertEquals(Success(20), runtime.runSync(fold(ok)))
        assertEquals(Failure(3), runtime.runSync(fold(bad)))
    }

    @Test
    fun `matchEffect lets a defect through`() {
        val boom = IllegalStateException("bug")
        val calls = AtomicInteger()
        val dying: Effect<Int, String> = Effect.die(boom)
        val exit = runtime.runExit(dying.matchEffect({ Effect.success(calls.incrementAndGet()) }, { Effect.success(it) }))
        assertEquals(Cause.die(boom), causeOf(exit))
        assertEquals(0, calls.get())
    }

    @Test
    fun `matchCause sees a defect`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        val program = dying.matchCause({ cause -> "defects ${cause.defects.map { it.message }}" }, { "value $it" })
        assertEquals(Success("defects [bug]"), runtime.runSync(program))
        assertEquals(Success("value 1"), runtime.runSync(Effect.success(1).matchCause({ "failed" }, { "value $it" })))
    }

    @Test
    fun `matchCauseEffect sees the whole cause and runs the chosen effect`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        val program: Effect<Int, String> = dying.matchCauseEffect({ cause -> Effect.fail("saw ${cause.defects.size} defect") }, { Effect.success(it) })
        assertEquals(Failure("saw 1 defect"), runtime.runSync(program))
    }

    @Test
    fun `result captures both typed outcomes and never fails with a typed error`() {
        val ok: Effect<Int, String> = Effect.success(1)
        val bad: Effect<Int, String> = Effect.fail("bad")
        val okResult: Effect<Result<Int, String>, Nothing> = ok.result()
        assertEquals(Success(Success(1)), runtime.runSync(okResult))
        assertEquals(Success(Failure("bad")), runtime.runSync(bad.result()))
    }

    @Test
    fun `result lets a defect through`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.result())))
    }

    @Test
    fun `exit captures every outcome including defects and interruption`() {
        val boom = IllegalStateException("bug")
        val programs: List<Effect<Int, String>> = listOf(
            Effect.success(1),
            Effect.fail("bad"),
            Effect.die(boom),
            Effect.failCause(Cause.interrupt(FiberId("#other"))),
        )
        programs.forEach { program -> assertEquals(Exit.Success(runtime.runExit(program)), runtime.runExit(program.exit())) }
    }

    @Test
    fun `orDie turns a throwable error into a defect with that same throwable`() {
        val boom = IllegalArgumentException("typed")
        val failing: Effect<Int, IllegalArgumentException> = Effect.fail(boom)
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(failing.orDie())))
    }

    @Test
    fun `orDie turns a non-throwable error into a defect that names the error`() {
        val failing: Effect<Int, String> = Effect.fail("bad thing")
        val defect = causeOf(runtime.runExit(failing.orDie())).defects.single()
        assertContains(defect.message.orEmpty(), "bad thing")
    }

    @Test
    fun `orDie keeps a success`() {
        val ok: Effect<Int, String> = Effect.success(1)
        assertEquals(Success(1), runtime.runSync(ok.orDie()))
    }

    @Test
    fun `orDieWith builds the defect from the error`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        val defect = causeOf(runtime.runExit(failing.orDieWith { IllegalStateException("converted $it") })).defects.single()
        assertIs<IllegalStateException>(defect)
        assertEquals("converted bad", defect.message)
    }

    @Test
    fun `tapError runs on a typed failure and keeps the original error`() {
        val seen = AtomicReference<String>()
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("bad"), runtime.runSync(failing.tapError { error -> Effect.sync { seen.set(error) } }))
        assertEquals("bad", seen.get())
    }

    @Test
    fun `tapError does not run on success or on a defect`() {
        val boom = IllegalStateException("bug")
        val calls = AtomicInteger()
        val ok: Effect<Int, String> = Effect.success(1)
        val dying: Effect<Int, String> = Effect.die(boom)
        assertEquals(Success(1), runtime.runSync(ok.tapError { Effect.sync { calls.incrementAndGet() } }))
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.tapError { Effect.sync { calls.incrementAndGet() } })))
        assertEquals(0, calls.get())
    }

    @Test
    fun `a failing tapError replaces the error with its own`() {
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Failure("tap failed"), runtime.runSync(failing.tapError { Effect.fail("tap failed") }))
    }

    @Test
    fun `tapCause runs for a defect and keeps the cause`() {
        val boom = IllegalStateException("bug")
        val seen = AtomicReference<Cause<String>>()
        val dying: Effect<Int, String> = Effect.die(boom)
        val exit = runtime.runExit(dying.tapCause { cause -> Effect.sync { seen.set(cause) } })
        assertEquals(Cause.die(boom), causeOf(exit))
        assertEquals(Cause.die(boom), seen.get())
    }

    @Test
    fun `tapCause runs for a typed failure and not for a success`() {
        val calls = AtomicInteger()
        val failing: Effect<Int, String> = Effect.fail("bad")
        val ok: Effect<Int, String> = Effect.success(1)
        assertEquals(Failure("bad"), runtime.runSync(failing.tapCause { Effect.sync { calls.incrementAndGet() } }))
        assertEquals(Success(1), runtime.runSync(ok.tapCause { Effect.sync { calls.incrementAndGet() } }))
        assertEquals(1, calls.get())
    }

    @Test
    fun `tapDefect runs only for a defect and keeps the cause`() {
        val boom = IllegalStateException("bug")
        val seen = AtomicReference<Throwable>()
        val dying: Effect<Int, String> = Effect.die(boom)
        val failing: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.tapDefect { defect -> Effect.sync { seen.set(defect) } })))
        assertSame(boom, seen.get())
        seen.set(null)
        assertEquals(Failure("bad"), runtime.runSync(failing.tapDefect { defect -> Effect.sync { seen.set(defect) } }))
        assertNull(seen.get())
    }

    @Test
    fun `tapBoth runs the side for the outcome and keeps it`() {
        val log = CopyOnWriteArrayList<String>()
        val ok: Effect<Int, String> = Effect.success(1)
        val bad: Effect<Int, String> = Effect.fail("bad")
        val tapped = { program: Effect<Int, String> ->
            program.tapBoth({ error -> Effect.sync { log.add("error $error") } }, { value -> Effect.sync { log.add("value $value") } })
        }
        assertEquals(Success(1), runtime.runSync(tapped(ok)))
        assertEquals(Failure("bad"), runtime.runSync(tapped(bad)))
        assertEquals(listOf("value 1", "error bad"), log.toList())
    }

    @Test
    fun `ignore discards a typed failure and a success`() {
        val ok: Effect<Int, String> = Effect.success(1)
        val bad: Effect<Int, String> = Effect.fail("bad")
        assertEquals(Success(Unit), runtime.runSync(ok.ignore()))
        assertEquals(Success(Unit), runtime.runSync(bad.ignore()))
    }

    @Test
    fun `ignore lets a defect through`() {
        val boom = IllegalStateException("bug")
        val dying: Effect<Int, String> = Effect.die(boom)
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.ignore())))
    }

    @Test
    fun `firstSuccessOf stops at the first success and does not run the rest`() {
        val log = CopyOnWriteArrayList<String>()
        val attempt = { name: String, succeeds: Boolean ->
            Effect.sync { log.add(name) }.flatMap { if (succeeds) Effect.success(name) else Effect.fail("$name failed") }
        }
        val program = Effect.firstSuccessOf(attempt("a", false), attempt("b", true), attempt("c", true))
        assertEquals(Success("b"), runtime.runSync(program))
        assertEquals(listOf("a", "b"), log.toList())
    }

    @Test
    fun `firstSuccessOf fails with the last error when everything fails`() {
        val a: Effect<Int, String> = Effect.fail("a")
        val b: Effect<Int, String> = Effect.fail("b")
        val c: Effect<Int, String> = Effect.fail("c")
        assertEquals(Failure("c"), runtime.runSync(Effect.firstSuccessOf(a, b, c)))
    }

    @Test
    fun `firstSuccessOf does not skip past a defect`() {
        val boom = IllegalStateException("bug")
        val calls = AtomicInteger()
        val dying: Effect<Int, String> = Effect.die(boom)
        val exit = runtime.runExit(Effect.firstSuccessOf(dying, Effect.sync { calls.incrementAndGet() }))
        assertEquals(Cause.die(boom), causeOf(exit))
        assertEquals(0, calls.get())
    }

    @Test
    fun `eventually retries a typed failure until it succeeds`() {
        val attempts = AtomicInteger()
        val flaky = Effect.sync { attempts.incrementAndGet() }.flatMap { n -> if (n < 4) Effect.fail("attempt $n") else Effect.success(n) }
        assertEquals(Success(4), runtime.runSync(flaky.eventually()))
        assertEquals(4, attempts.get())
    }

    @Test
    fun `eventually does not retry a defect`() {
        val boom = IllegalStateException("bug")
        val attempts = AtomicInteger()
        val dying: Effect<Int, String> = Effect.sync { attempts.incrementAndGet() }.flatMap { Effect.die(boom) }
        assertEquals(Cause.die(boom), causeOf(runtime.runExit(dying.eventually())))
        assertEquals(1, attempts.get())
    }
}
