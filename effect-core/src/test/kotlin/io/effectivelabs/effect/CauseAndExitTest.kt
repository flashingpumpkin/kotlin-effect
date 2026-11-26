package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CauseAndExitTest {
    @Test
    fun `failures lists every typed error in order`() {
        val cause = Cause.fail("a").combine(Cause.die(IllegalStateException("bug"))).combine(Cause.fail("b"))
        assertEquals(listOf("a", "b"), cause.failures)
    }

    @Test
    fun `defects lists every defect in order`() {
        val first = IllegalStateException("first")
        val second = IllegalArgumentException("second")
        val cause = Cause.die(first).combine(Cause.fail("typed")).combine(Cause.die(second))
        assertEquals(listOf<Throwable>(first, second), cause.defects)
    }

    @Test
    fun `hasFails, hasDies and hasInterrupts report which reasons are present`() {
        val fail = Cause.fail("a")
        val die = Cause.die(IllegalStateException("bug"))
        val interrupt = Cause.interrupt(FiberId("#1"))
        assertTrue(fail.hasFails())
        assertFalse(fail.hasDies())
        assertFalse(fail.hasInterrupts())
        assertTrue(die.hasDies())
        assertFalse(die.hasFails())
        assertTrue(interrupt.hasInterrupts())
        assertFalse(interrupt.hasFails())
        val all = fail.combine(die).combine(interrupt)
        assertTrue(all.hasFails() && all.hasDies() && all.hasInterrupts())
    }

    @Test
    fun `hasInterruptsOnly is true only when every reason is an interruption`() {
        val interrupts = Cause.interrupt(FiberId("#1")).combine(Cause.interrupt(FiberId("#2")))
        assertTrue(interrupts.hasInterruptsOnly())
        assertFalse(Cause.fail("a").combine(Cause.interrupt(FiberId("#1"))).hasInterruptsOnly())
        assertFalse(Cause.die(IllegalStateException("bug")).hasInterruptsOnly())
        assertFalse(Cause.fail("a").hasInterruptsOnly())
    }

    @Test
    fun `map transforms every typed error and keeps defects and interruptions`() {
        val boom = IllegalStateException("bug")
        val cause = Cause.fail("a").combine(Cause.die(boom)).combine(Cause.interrupt(FiberId("#1"))).combine(Cause.fail("bcd"))
        val expected = Cause.fail(1).combine(Cause.die(boom)).combine(Cause.interrupt(FiberId("#1"))).combine(Cause.fail(3))
        assertEquals(expected, cause.map { it.length })
    }

    @Test
    fun `map with identity gives an equal cause`() {
        val cause = Cause.fail("a").combine(Cause.die(IllegalStateException("bug")))
        assertEquals(cause, cause.map { it })
    }

    @Test
    fun `combine keeps the reasons of both causes in order`() {
        val boom = IllegalStateException("bug")
        val left = Cause.fail("a").combine(Cause.die(boom))
        val right = Cause.fail("b").combine(Cause.interrupt(FiberId("#1")))
        val combined = left.combine(right)
        assertEquals(left.reasons + right.reasons, combined.reasons)
        assertEquals(4, combined.reasons.size)
    }

    @Test
    fun `combine is associative`() {
        val a = Cause.fail("a")
        val b = Cause.die(IllegalStateException("bug"))
        val c = Cause.interrupt(FiberId("#1"))
        assertEquals(a.combine(b).combine(c), a.combine(b.combine(c)))
    }

    @Test
    fun `findError returns the first typed error when there is no defect`() {
        assertEquals(Success("a"), Cause.fail("a").combine(Cause.fail("b")).findError())
        assertEquals(Success("a"), Cause.fail("a").combine(Cause.interrupt(FiberId("#1"))).findError())
    }

    @Test
    fun `findError turns typed errors into defects when a defect is present`() {
        val boom = IllegalStateException("bug")
        val found = Cause.fail("a").combine(Cause.die(boom)).findError()
        assertTrue(found is Failure, "found $found")
        assertTrue(found.reason.failures.isEmpty())
        assertEquals(listOf("Typed error alongside a defect: a", "bug"), found.reason.defects.map { it.message })
    }

    @Test
    fun `findError gives an interruption-only cause back unchanged`() {
        val cause = Cause.interrupt(FiberId("#1"))
        assertEquals(Failure(cause), cause.findError())
    }

    @Test
    fun `pretty names every reason`() {
        val text = Cause.fail("typed error")
            .combine(Cause.die(IllegalStateException("defect message")))
            .combine(Cause.interrupt(FiberId("#77")))
            .pretty()
        assertContains(text, "typed error")
        assertContains(text, "IllegalStateException")
        assertContains(text, "defect message")
        assertContains(text, "#77")
    }

    @Test
    fun `causes with the same reasons are equal and share a hash code`() {
        val boom = IllegalStateException("bug")
        val one = Cause.fail("a").combine(Cause.die(boom))
        val two = Cause.fail("a").combine(Cause.die(boom))
        assertEquals(one, two)
        assertEquals(one.hashCode(), two.hashCode())
    }

    @Test
    fun `causes with different reasons are not equal`() {
        assertNotEquals(Cause.fail("a"), Cause.fail("b"))
        assertNotEquals<Cause<String>>(Cause.fail("a"), Cause.fail("a").combine(Cause.fail("a")))
        assertNotEquals<Cause<Nothing>>(Cause.die(IllegalStateException("x")), Cause.die(IllegalStateException("x")))
        assertNotEquals<Cause<Nothing>>(Cause.interrupt(FiberId("#1")), Cause.interrupt(FiberId("#2")))
    }

    @Test
    fun `exit constructors build the matching exits`() {
        val boom = IllegalStateException("bug")
        assertEquals(Exit.Success(1), Exit.success(1))
        assertEquals(Exit.Failure(Cause.fail("a")), Exit.fail("a"))
        assertEquals(Exit.Failure(Cause.die(boom)), Exit.die(boom))
        assertEquals(Exit.Failure(Cause.interrupt(FiberId("#1"))), Exit.interrupt(FiberId("#1")))
        assertEquals(Exit.Failure(Cause.fail("a")), Exit.failCause(Cause.fail("a")))
    }

    @Test
    fun `exits are equal by value`() {
        assertEquals<Exit<Int, String>>(Exit.success(1), Exit.success(1))
        assertNotEquals<Exit<Int, String>>(Exit.success(1), Exit.fail("1"))
        assertEquals<Exit<Int, String>>(Exit.fail("a"), Exit.fail("a"))
    }

    @Test
    fun `toResult turns a success into Success and a failure into its cause`() {
        val boom = IllegalStateException("bug")
        val ok: Exit<Int, String> = Exit.success(1)
        val bad: Exit<Int, String> = Exit.fail("a")
        val dead: Exit<Int, String> = Exit.die(boom)
        assertEquals(Success(1), ok.toResult())
        assertEquals(Failure(Cause.fail("a")), bad.toResult())
        assertEquals(Failure(Cause.die(boom)), dead.toResult())
    }
}
