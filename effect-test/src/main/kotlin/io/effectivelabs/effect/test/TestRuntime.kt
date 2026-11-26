@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FailureReporter
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.InternalEffectApi
import io.effectivelabs.effect.Random

/**
 * A runtime on a [TestClock] and a seeded [Random], with fibers on virtual threads.
 *
 * @property clock The virtual clock of this runtime.
 */
public class TestRuntime private constructor(
    public val clock: TestClock,
    delegate: EffectRuntime,
) : EffectRuntime by delegate {
    /** Creates test runtimes. */
    public companion object {
        /**
         * Creates a runtime whose randomness is [Random.seeded] with [seed]. Forked fibers run on [executor], which
         * defaults to virtual threads. Pass a decorated executor to keep context propagation under virtual time.
         * Named effects are wrapped by [interceptors] and unseen failures go to [reporters], as with
         * [EffectRuntime.create].
         */
        public fun create(
            seed: Long = 0,
            executor: FiberExecutor = FiberExecutor.of(Thread.ofVirtual().name("effect-test-fiber-", 0).factory()),
            interceptors: List<Interceptor> = emptyList(),
            reporters: List<FailureReporter> = emptyList(),
        ): TestRuntime {
            val clock = TestClock()
            return TestRuntime(clock, EffectRuntime.create(clock, Random.seeded(seed), executor, clock.observer, interceptors, reporters))
        }
    }
}

/** Returns the value of a [Success] or throws [AssertionError] for a [Failure]. */
public fun <A, E> expectSuccess(result: Result<A, E>): A = when (result) {
    is Success -> result.value
    is Failure -> throw AssertionError("Expected a success, but the effect failed with: ${result.reason}")
}

/** Returns the error of a [Failure] or throws [AssertionError] for a [Success]. */
public fun <A, E> expectFailure(result: Result<A, E>): E = when (result) {
    is Failure -> result.reason
    is Success -> throw AssertionError("Expected a failure, but the effect succeeded with: ${result.value}")
}
