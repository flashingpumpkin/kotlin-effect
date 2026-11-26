package io.effectivelabs.effect.spring

import io.micrometer.context.ContextSnapshotFactory

/**
 * Propagates every thread-local registered with Micrometer's context-propagation library, such as the current
 * Observation, into forked fibers.
 */
public class MicrometerFiberContextPropagator(private val snapshots: ContextSnapshotFactory) : FiberContextPropagator {
    /** Captures the thread-locals registered with Micrometer context propagation. */
    override fun capture(): FiberContextSnapshot {
        val captured = snapshots.captureAll()
        return FiberContextSnapshot { fiber -> captured.wrap(fiber) }
    }
}
