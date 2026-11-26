package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertEquals

class ArityCombinationTest {
    private fun value(n: Int): Effect<Int, String> = Effect.success(n)

    private fun error(name: String): Effect<Int, String> = Effect.fail(name)

    @Test
    fun `all with a combine function passes every value in argument order for two to five effects`() = withRuntime { runtime ->
        assertEquals(Success("1,2"), runtime.runSync(Effect.all(value(1), value(2)) { a, b -> "$a,$b" }))
        assertEquals(Success("1,2,3"), runtime.runSync(Effect.all(value(1), value(2), value(3)) { a, b, c -> "$a,$b,$c" }))
        assertEquals(
            Success("1,2,3,4"),
            runtime.runSync(Effect.all(value(1), value(2), value(3), value(4)) { a, b, c, d -> "$a,$b,$c,$d" }),
        )
        assertEquals(
            Success("1,2,3,4,5"),
            runtime.runSync(Effect.all(value(1), value(2), value(3), value(4), value(5)) { a, b, c, d, e -> "$a,$b,$c,$d,$e" }),
        )
    }

    @Test
    fun `all with a combine function passes every value in argument order for six to nine effects`() = withRuntime { runtime ->
        assertEquals(
            Success("1,2,3,4,5,6"),
            runtime.runSync(
                Effect.all(value(1), value(2), value(3), value(4), value(5), value(6)) { a, b, c, d, e, f -> "$a,$b,$c,$d,$e,$f" },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7"),
            runtime.runSync(
                Effect.all(value(1), value(2), value(3), value(4), value(5), value(6), value(7)) { a, b, c, d, e, f, g ->
                    "$a,$b,$c,$d,$e,$f,$g"
                },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7,8"),
            runtime.runSync(
                Effect.all(value(1), value(2), value(3), value(4), value(5), value(6), value(7), value(8)) { a, b, c, d, e, f, g, h ->
                    "$a,$b,$c,$d,$e,$f,$g,$h"
                },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7,8,9"),
            runtime.runSync(
                Effect.all(value(1), value(2), value(3), value(4), value(5), value(6), value(7), value(8), value(9)) { a, b, c, d, e, f, g, h, i ->
                    "$a,$b,$c,$d,$e,$f,$g,$h,$i"
                },
            ),
        )
    }

    @Test
    fun `all with a combine function fails with the first failure and skips the effects after it`() = withRuntime { runtime ->
        val ran = mutableListOf<Int>()
        val tracked = { n: Int -> Effect.sync { ran.add(n) }.andThen(value(n)) }
        val result = runtime.runSync(Effect.all(tracked(1), error("second"), tracked(3), tracked(4)) { a, b, c, d -> a + b + c + d })
        assertEquals(Failure("second"), result)
        assertEquals(listOf(1), ran)
    }

    @Test
    fun `validate with a combine function passes every value in argument order for four to nine effects`() = withRuntime { runtime ->
        assertEquals(
            Success("1,2,3,4"),
            runtime.runSync(Effect.validate(value(1), value(2), value(3), value(4)) { a, b, c, d -> "$a,$b,$c,$d" }),
        )
        assertEquals(
            Success("1,2,3,4,5"),
            runtime.runSync(Effect.validate(value(1), value(2), value(3), value(4), value(5)) { a, b, c, d, e -> "$a,$b,$c,$d,$e" }),
        )
        assertEquals(
            Success("1,2,3,4,5,6"),
            runtime.runSync(
                Effect.validate(value(1), value(2), value(3), value(4), value(5), value(6)) { a, b, c, d, e, f -> "$a,$b,$c,$d,$e,$f" },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7"),
            runtime.runSync(
                Effect.validate(value(1), value(2), value(3), value(4), value(5), value(6), value(7)) { a, b, c, d, e, f, g ->
                    "$a,$b,$c,$d,$e,$f,$g"
                },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7,8"),
            runtime.runSync(
                Effect.validate(value(1), value(2), value(3), value(4), value(5), value(6), value(7), value(8)) { a, b, c, d, e, f, g, h ->
                    "$a,$b,$c,$d,$e,$f,$g,$h"
                },
            ),
        )
        assertEquals(
            Success("1,2,3,4,5,6,7,8,9"),
            runtime.runSync(
                Effect.validate(value(1), value(2), value(3), value(4), value(5), value(6), value(7), value(8), value(9)) { a, b, c, d, e, f, g, h, i ->
                    "$a,$b,$c,$d,$e,$f,$g,$h,$i"
                },
            ),
        )
    }

    @Test
    fun `validate with a combine function collects every typed error in argument order`() = withRuntime { runtime ->
        val result = runtime.runSync(Effect.validate(error("a"), value(2), error("c"), error("d")) { a, b, c, d -> a + b + c + d })
        assertEquals(Failure(NonEmptyList.of("a", "c", "d")), result)
    }
}
