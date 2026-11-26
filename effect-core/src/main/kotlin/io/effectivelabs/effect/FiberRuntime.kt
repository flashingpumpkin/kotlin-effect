@file:Suppress("UNCHECKED_CAST")
@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal enum class ForkKind { Child, Daemon }

internal class RuntimeCore(
    val clock: Clock,
    val random: Random,
    val executor: FiberExecutor,
    val observer: FiberObserver,
    val interceptors: List<Interceptor>,
    val reporters: List<FailureReporter>,
) {
    private val ids = AtomicLong()
    val daemons: MutableSet<FiberRuntime> = ConcurrentHashMap.newKeySet()
    val closed = AtomicBoolean(false)

    fun nextId(): FiberId = FiberId("#${ids.incrementAndGet()}")

    fun report(cause: Cause<Any?>) {
        reporters.forEach { reporter ->
            try {
                reporter.report(cause)
            } catch (thrown: Exception) {
                Thread.currentThread().let { it.uncaughtExceptionHandler.uncaughtException(it, thrown) }
            }
        }
    }
}

internal class LiveRuntime(
    clock: Clock,
    random: Random,
    executor: FiberExecutor,
    observer: FiberObserver,
    interceptors: List<Interceptor>,
    reporters: List<FailureReporter>,
) : EffectRuntime {
    private val core = RuntimeCore(clock, random, executor, observer, interceptors.toList(), reporters.toList())

    override fun <A, E> runExit(effect: Effect<A, E>): Exit<A, E> =
        FiberRuntime(core, core.nextId(), FiberOrigin.RunSync, emptyMap()).runOnCurrentThread(effect) as Exit<A, E>

    override fun <A, E> runFork(effect: Effect<A, E>): Fiber<A, E> {
        check(!core.closed.get()) { "The runtime is closed" }
        val fiber = FiberRuntime(core, core.nextId(), FiberOrigin.RunFork, emptyMap())
        fiber.attachTo(core.daemons)
        fiber.start(effect)
        return fiber as Fiber<A, E>
    }

    override fun <A, E> runFuture(effect: Effect<A, E>): CompletableFuture<Result<A, E>> {
        check(!core.closed.get()) { "The runtime is closed" }
        val future = CompletableFuture<Result<A, E>>()
        val fiber = FiberRuntime(core, core.nextId(), FiberOrigin.RunFork, emptyMap())
        fiber.attachTo(core.daemons)
        fiber.onEnded = { exit ->
            when (exit) {
                is Exit.Success -> future.complete(Success(exit.value as A))
                is Exit.Failure -> when (val error = exit.cause.findError()) {
                    is Success -> future.complete(Failure(error.value as E))
                    is Failure -> future.completeExceptionally(FiberFailure(exit.cause))
                }
            }
        }
        future.whenComplete { _, _ -> if (future.isCancelled) fiber.requestInterrupt(FiberId("future")) }
        fiber.start(effect)
        return future
    }

    override fun close() {
        core.closed.set(true)
        val closer = FiberId("runtime")
        val caller = Thread.currentThread()
        do {
            val others = ArrayList(core.daemons).filterNot { it.runsOn(caller) }
            others.forEach { it.requestInterrupt(closer) }
            others.forEach { it.awaitBlocking() }
        } while (others.isNotEmpty())
        ArrayList(core.daemons).forEach { it.requestInterrupt(closer) }
    }
}

private sealed interface Frame {
    class OnSuccess(val f: (Any?) -> Effect<Any?, Any?>) : Frame

    class OnBoth(val onFailure: (Cause<Any?>) -> Effect<Any?, Any?>, val onSuccess: (Any?) -> Effect<Any?, Any?>) : Frame

    class RestoreInterruptible(val previous: InterruptMode) : Frame

    class RegionEnd(val token: Any, val onInterrupted: () -> Effect<Any?, Any?>, val childrenBefore: Set<Any>) : Frame
}

private sealed interface Next {
    class Run(val effect: Effect<Any?, Any?>) : Next

    class Stop(val exit: Exit<Any?, Any?>) : Next
}

private enum class RegionOutcome { Completed, Interrupted }

private enum class InterruptSource { Fiber, Thread }

private object Idle

private object Parked

private object Woken

private object Cancelled

private class RestoreTo(private val previous: InterruptMode) : Restore {
    override fun <A, E> invoke(effect: Effect<A, E>): Effect<A, E> = InterruptStatus(previous, effect)
}

internal class FiberRuntime(
    val runtime: RuntimeCore,
    override val id: FiberId,
    private val origin: FiberOrigin,
    inheritedLocals: Map<FiberRef<*>, Any?>,
) : Fiber<Any?, Any?> {
    val locals: MutableMap<FiberRef<*>, Any?> = HashMap(inheritedLocals)

    private val lock = ReentrantLock()
    private lateinit var thread: Thread
    private var mode = InterruptMode.Interruptible

    @Volatile
    private var interruptSignal = false
    private var interruptSource = InterruptSource.Fiber
    private val pendingInterrupts = ArrayList<FiberId>()
    private val pendingRegions = HashSet<Any>()
    private val activeRegions = HashSet<Any>()
    private val children: MutableSet<FiberRuntime> = ConcurrentHashMap.newKeySet()
    private val exit = OneShot<Exit<Any?, Any?>>()
    private var ended = false
    private var sentInterrupt = false
    private var blockedOn: Any = Unkeyed
    private var detach: () -> Unit = {}
    var unobserved = origin == FiberOrigin.RunFork
    var onEnded: (Exit<Any?, Any?>) -> Unit = {}

    @Volatile
    private var waitCell = AtomicReference<Any>(Idle)

    fun attachTo(registry: MutableSet<FiberRuntime>) {
        registry.add(this)
        detach = { registry.remove(this) }
    }

    fun fork(effect: Effect<Any?, Any?>, kind: ForkKind): FiberRuntime {
        val child = FiberRuntime(runtime, runtime.nextId(), FiberOrigin.Fork, locals)
        child.unobserved = kind == ForkKind.Daemon
        child.attachTo(
            when (kind) {
                ForkKind.Child -> children
                ForkKind.Daemon -> runtime.daemons
            },
        )
        child.start(effect)
        return child
    }

    fun start(effect: Effect<Any?, Any?>) {
        runtime.observer.onStart(id, origin)
        try {
            runtime.executor.start {
                lock.withLock { thread = Thread.currentThread() }
                runToCompletion(effect)
            }
        } catch (rejected: Throwable) {
            lock.withLock { ended = true }
            detach()
            exit.complete(Exit.die(rejected))
            onEnded(Exit.die(rejected))
            runtime.observer.onEnd(id, origin)
            throw rejected
        }
    }

    fun runsOn(candidate: Thread): Boolean = lock.withLock { ::thread.isInitialized && thread === candidate }

    fun wakeBlockedOn(key: Any) {
        lock.withLock {
            if (blockedOn === key) {
                sentInterrupt = true
                thread.interrupt()
            }
        }
    }

    fun runOnCurrentThread(effect: Effect<Any?, Any?>): Exit<Any?, Any?> {
        runtime.observer.onStart(id, origin)
        lock.withLock { thread = Thread.currentThread() }
        val exit = runToCompletion(effect)
        if (interruptSource == InterruptSource.Thread) Thread.currentThread().interrupt()
        return exit
    }

    fun awaitBlocking() {
        exit.join()
    }

    fun requestInterrupt(by: FiberId) {
        lock.withLock {
            if (!ended) {
                pendingInterrupts.add(by)
                interruptSignal = true
                wake()
            }
        }
    }

    fun interruptRegion(token: Any) {
        lock.withLock {
            if (token in activeRegions) {
                pendingRegions.add(token)
                interruptSignal = true
                wake()
            }
        }
    }

    fun openRegion(token: Any) {
        lock.withLock { activeRegions.add(token) }
    }

    fun <A> runNested(effect: Effect<A, Any?>): Exit<A, Any?> {
        check(Thread.currentThread() === thread) { "bind() was called from a different fiber than the one running its effect block." }
        return runLoop(effect) as Exit<A, Any?>
    }

    fun <A> local(ref: FiberRef<A>): A = if (ref in locals) locals[ref] as A else ref.initial

    override fun await(): Effect<Exit<Any?, Any?>, Nothing> = exit.await { Succeed(it) }

    override fun join(): Effect<Any?, Any?> = FlatMap(await()) { Effect.done(it) }

    override fun interrupt(): Effect<Exit<Any?, Any?>, Nothing> = FlatMap(interruptFork()) { await() }

    override fun interruptFork(): Effect<Unit, Nothing> = WithFiber { caller -> Sync { requestInterrupt(caller.id) } }

    override fun status(): Effect<FiberStatus<Any?, Any?>, Nothing> = Sync {
        exit.peek().map { FiberStatus.Done(it) }.ifEmpty { listOf(FiberStatus.Running) }.first()
    }

    private fun wake() {
        if (mode == InterruptMode.Interruptible && ::thread.isInitialized) {
            if (waitCell.compareAndSet(Parked, Woken)) runtime.observer.onResume(id)
            sentInterrupt = true
            thread.interrupt()
        }
    }

    private fun runToCompletion(effect: Effect<Any?, Any?>): Exit<Any?, Any?> {
        val result = try {
            runLoop(effect)
        } catch (fatal: Throwable) {
            Exit.die(fatal)
        }
        setMode(InterruptMode.Uninterruptible)
        val orphans = ArrayList(children)
        orphans.forEach { it.requestInterrupt(id) }
        orphans.forEach { runLoop(it.await()) }
        lock.withLock {
            ended = true
            consumeInterruptFlag()
        }
        detach()
        if (unobserved && result is Exit.Failure && result.cause.hasDies()) runtime.report(result.cause)
        exit.complete(result)
        onEnded(result)
        runtime.observer.onEnd(id, origin)
        return result
    }

    fun childrenNow(): Set<FiberRuntime> = HashSet(children)

    fun awaitChildrenExcept(known: Set<FiberRuntime>): Effect<Any?, Nothing> =
        Defer { forEachSequential(ArrayList(children).filterNot { it in known }) { it.await() } }

    private fun runLoop(start: Effect<Any?, Any?>): Exit<Any?, Any?> {
        val stack = ArrayDeque<Frame>()
        var current = start
        var mayInterrupt = true
        while (true) {
            if (mayInterrupt && shouldInterrupt()) current = Fail(interruptionCause())
            mayInterrupt = true
            try {
                when (val node = current) {
                    is Succeed -> when (val next = resumeWithValue(stack, node.value)) {
                        is Next.Run -> current = next.effect
                        is Next.Stop -> return next.exit
                    }
                    is Fail -> when (val next = resumeWithFailure(stack, node.cause)) {
                        is Next.Run -> current = next.effect
                        is Next.Stop -> return next.exit
                    }
                    is Sync -> {
                        current = Succeed(node.block())
                        mayInterrupt = false
                    }
                    is Blocking -> {
                        current = blockOn(node)
                        mayInterrupt = false
                    }
                    is Defer -> current = node.block()
                    is FlatMap<*, *, *> -> {
                        stack.addLast(Frame.OnSuccess(node.f as (Any?) -> Effect<Any?, Any?>))
                        current = node.self
                    }
                    is Fold<*, *, *, *> -> {
                        stack.addLast(
                            Frame.OnBoth(
                                node.onFailure as (Cause<Any?>) -> Effect<Any?, Any?>,
                                node.onSuccess as (Any?) -> Effect<Any?, Any?>,
                            ),
                        )
                        current = node.self
                    }
                    is InterruptStatus -> {
                        stack.addLast(Frame.RestoreInterruptible(mode))
                        setMode(node.mode)
                        current = node.effect
                    }
                    is Mask -> {
                        val previous = mode
                        stack.addLast(Frame.RestoreInterruptible(previous))
                        setMode(node.mode)
                        current = node.f(RestoreTo(previous))
                    }
                    is WithFiber -> current = node.f(this)
                    is Async<*, *> -> {
                        current = awaitCallback(node as Async<Any?, Any?>)
                        mayInterrupt = false
                    }
                    is Region -> {
                        openRegion(node.token)
                        stack.addLast(Frame.RegionEnd(node.token, node.onInterrupted, HashSet<Any>(children)))
                        current = node.effect
                    }
                }
            } catch (abort: BindAbort) {
                current = Fail(abort.failure)
            } catch (interrupted: InterruptedException) {
                current = Fail(threadInterruption())
            } catch (thrown: Throwable) {
                if (thrown is VirtualMachineError && thrown !is StackOverflowError) throw thrown
                current = Fail(Cause.die(thrown))
            }
        }
    }

    private fun resumeWithValue(stack: ArrayDeque<Frame>, value: Any?): Next {
        var leftRegion = false
        while (stack.isNotEmpty()) {
            when (val frame = stack.removeLast()) {
                is Frame.OnSuccess -> return if (leftRegion && shouldInterrupt()) Next.Run(Fail(interruptionCause())) else Next.Run(frame.f(value))
                is Frame.OnBoth -> return if (leftRegion && shouldInterrupt()) Next.Run(Fail(interruptionCause())) else Next.Run(frame.onSuccess(value))
                is Frame.RestoreInterruptible -> {
                    setMode(frame.previous)
                    leftRegion = true
                }
                is Frame.RegionEnd -> closeRegion(frame.token)
            }
        }
        return if (leftRegion && shouldInterrupt()) Next.Stop(Exit.Failure(interruptionCause())) else Next.Stop(Exit.Success(value))
    }

    private fun resumeWithFailure(stack: ArrayDeque<Frame>, cause: Cause<Any?>): Next {
        var unwinding = cause
        while (stack.isNotEmpty()) {
            when (val frame = stack.removeLast()) {
                is Frame.OnSuccess -> {}
                is Frame.OnBoth -> if (shouldInterrupt()) unwinding = interrupting(unwinding) else return Next.Run(frame.onFailure(unwinding))
                is Frame.RestoreInterruptible -> setMode(frame.previous)
                is Frame.RegionEnd -> if (closeRegion(frame.token) == RegionOutcome.Interrupted) {
                    val forkedInside = ArrayList(children).filterNot { it in frame.childrenBefore }
                    return Next.Run(FlatMap(stopAndAwait(forkedInside)) { frame.onInterrupted() })
                }
            }
        }
        return Next.Stop(Exit.Failure(unwinding))
    }

    private fun awaitCallback(node: Async<Any?, Any?>): Effect<Any?, Any?> {
        val cell = AtomicReference<Any>(Idle)
        waitCell = cell
        val canceller = node.register { result -> deliver(cell, result) }
        while (true) {
            val state = cell.get()
            when {
                state is Effect<*, *> -> return state
                shouldInterrupt() -> if (cell.compareAndSet(state, Cancelled)) {
                    if (state === Parked) runtime.observer.onResume(id)
                    val cancelled = runUninterruptibly(canceller)
                    return Fail(
                        when (cancelled) {
                            is Exit.Success -> interruptionCause()
                            is Exit.Failure -> interruptionCause().combine(cancelled.cause)
                        },
                    )
                }
                state === Parked -> {
                    LockSupport.park(this)
                    lock.withLock { consumeInterruptFlag() }
                }
                else -> if (cell.compareAndSet(state, Parked)) runtime.observer.onSuspend(id)
            }
        }
    }

    private fun blockOn(node: Blocking<Any?>): Effect<Any?, Any?> {
        val cell = AtomicReference<Any>(Parked)
        waitCell = cell
        lock.withLock { blockedOn = node.key }
        runtime.observer.onBlocked(id, thread)
        runtime.observer.onSuspend(id)
        try {
            return Succeed(node.block())
        } finally {
            lock.withLock { blockedOn = Unkeyed }
            if (cell.compareAndSet(Parked, Idle)) runtime.observer.onResume(id)
            runtime.observer.onUnblocked(id)
        }
    }

    private fun deliver(cell: AtomicReference<Any>, result: Effect<Any?, Any?>) {
        while (true) {
            val state = cell.get()
            if (state is Effect<*, *> || state === Cancelled) return
            if (cell.compareAndSet(state, result)) {
                if (state === Parked) runtime.observer.onResume(id)
                LockSupport.unpark(thread)
                return
            }
        }
    }

    private fun stopAndAwait(fibers: List<FiberRuntime>): Effect<Any?, Nothing> =
        FlatMap(Sync { fibers.forEach { it.requestInterrupt(id) } }) { forEachSequential(fibers) { it.await() } }

    private fun runUninterruptibly(effect: Effect<Any?, Nothing>): Exit<Any?, Any?> {
        val previous = mode
        setMode(InterruptMode.Uninterruptible)
        val outcome = runLoop(effect)
        setMode(previous)
        return outcome
    }

    private fun consumeInterruptFlag() {
        val flagged = Thread.interrupted()
        if (flagged && !sentInterrupt) {
            interruptSource = InterruptSource.Thread
            if (pendingInterrupts.isEmpty()) pendingInterrupts.add(id)
            interruptSignal = true
        }
        sentInterrupt = false
    }

    private fun interrupting(cause: Cause<Any?>): Cause<Any?> {
        val kept = (cause.reasons.filter { it !is Cause.Fail } + interruptionCause().reasons).distinct()
        return Cause(NonEmptyList(kept.first(), kept.drop(1)))
    }

    private fun shouldInterrupt(): Boolean = interruptSignal && mode == InterruptMode.Interruptible

    private fun setMode(next: InterruptMode) {
        lock.withLock {
            mode = next
            if (next == InterruptMode.Uninterruptible) consumeInterruptFlag()
        }
    }

    private fun interruptionCause(): Cause<Nothing> = lock.withLock {
        val interruptors = pendingInterrupts.ifEmpty { listOf(id) }.distinct()
        Cause(NonEmptyList(Cause.Interrupt(interruptors.first()), interruptors.drop(1).map { Cause.Interrupt(it) }))
    }

    private fun threadInterruption(): Cause<Nothing> = lock.withLock {
        if (!interruptSignal) {
            interruptSource = InterruptSource.Thread
            pendingInterrupts.add(id)
            interruptSignal = true
        }
        Cause.interrupt(pendingInterrupts.ifEmpty { listOf(id) }.first())
    }

    private fun closeRegion(token: Any): RegionOutcome = lock.withLock {
        activeRegions.remove(token)
        val interrupted = pendingRegions.remove(token)
        interruptSignal = pendingInterrupts.isNotEmpty() || pendingRegions.isNotEmpty()
        if (!interruptSignal) consumeInterruptFlag()
        if (interrupted) RegionOutcome.Interrupted else RegionOutcome.Completed
    }
}

/**
 * A value local to each fiber. A forked fiber starts with a copy of its parent's values, and its own changes stay
 * local. It plays the part that a `ThreadLocal` plays for threads.
 */
public class FiberRef<A> internal constructor(internal val initial: A) {
    /** Reads the current fiber's value, or the initial value when the fiber has not set one. */
    public fun get(): Effect<A, Nothing> = WithFiber { fiber -> Succeed(fiber.local(this)) }

    /** Sets the current fiber's value. Other fibers do not see it, except fibers forked afterwards. */
    public fun set(value: A): Effect<Unit, Nothing> = WithFiber { fiber -> Sync { fiber.locals[this] = value } }

    /**
     * Runs [effect] with the value set to [value] and restores the previous value afterwards, however [effect] ends.
     * Fibers forked inside [effect] inherit [value].
     */
    public fun <B, E> locally(value: A, effect: Effect<B, E>): Effect<B, E> = WithFiber { fiber ->
        val previous = fiber.local(this)
        Effect.acquireUseRelease(set(value), { effect }, { _, _ -> Sync { fiber.locals[this] = previous } })
    }

    /** Creates fiber references. */
    public companion object {
        /** Creates a fiber reference whose value is [initial] on every fiber until it is set. */
        public fun <A> make(initial: A): Effect<FiberRef<A>, Nothing> = Sync { FiberRef(initial) }
    }
}
