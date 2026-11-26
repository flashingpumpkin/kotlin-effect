package io.effectivelabs.effect.spring

import io.effectivelabs.effect.FiberExecutor

/**
 * Captures one kind of thread-bound context on the thread that forks a fiber.
 *
 * [capture] runs on the forking fiber's thread. The returned snapshot restores the context on the child fiber's thread.
 */
public fun interface FiberContextPropagator {
    /** Captures the context of the calling thread, to be put in place on the thread of a forked fiber. */
    public fun capture(): FiberContextSnapshot
}

/**
 * Thread-bound context captured on a forking thread.
 *
 * [wrap] returns a runnable that installs the context, runs the fiber, and then resets the running thread's context
 * to what it was before, so a pooled thread is handed back clean.
 */
public fun interface FiberContextSnapshot {
    /** Returns a task that runs [fiber] with the captured context in place and restores what was there before. */
    public fun wrap(fiber: Runnable): Runnable
}

/**
 * A [FiberExecutor] that captures every [FiberContextPropagator]'s context when a fiber is forked and restores it
 * around the fiber on the thread [delegate] starts it on. The first propagator's context is installed first.
 */
public class ContextPropagatingFiberExecutor(
    private val delegate: FiberExecutor,
    private val propagators: List<FiberContextPropagator>,
) : FiberExecutor {
    /** Starts the fiber's thread with the context captured on the thread that forks it. */
    override fun start(fiber: Runnable) {
        val snapshots = propagators.map { it.capture() }
        delegate.start(snapshots.foldRight(fiber) { snapshot, wrapped -> snapshot.wrap(wrapped) })
    }
}
