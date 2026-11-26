package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Latch
import io.effectivelabs.effect.Queue
import io.effectivelabs.effect.Semaphore
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.test.expectSuccess
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CoordinationDocs {
    data object Busy

    private val runtime = EffectRuntime.create()

    @Test
    fun `withPermit limits how many run at once`() {
        val running = AtomicInteger()
        val most = AtomicInteger()
        val export: Effect<Unit, Nothing> = Effect.sync { most.accumulateAndGet(running.incrementAndGet()) { a, b -> maxOf(a, b) } }
            .andThen(Effect.yieldNow)
            .andThen(Effect.sync { running.decrementAndGet() })
            .asUnit()

        val program: Effect<List<Unit>, Nothing> = effect {
            val connections = Semaphore.make(2).bind()
            Effect.forEach(1..20, Concurrency.Unbounded) { connections.withPermit(export) }.bind()
        }

        runtime.runSync(program)

        assertTrue(most.get() <= 2)
    }

    @Test
    fun `take, release and available`() {
        val program: Effect<List<Int>, Nothing> = effect {
            val loadingBays = Semaphore.make(3).bind()
            loadingBays.take(2).bind()
            val whileUnloading = loadingBays.available().bind()
            loadingBays.release(2).bind()
            listOf(whileUnloading, loadingBays.available().bind())
        }

        assertEquals(Success(listOf(1, 3)), runtime.runSync(program))
    }

    @Test
    fun `withPermits holds several permits`() {
        val program: Effect<List<Int>, Nothing> = effect {
            val loadingBays = Semaphore.make(3).bind()
            val duringBigDelivery = loadingBays.withPermits(2, loadingBays.available()).bind()
            listOf(duringBigDelivery, loadingBays.available().bind())
        }

        assertEquals(Success(listOf(1, 3)), runtime.runSync(program))
    }

    @Test
    fun `tryTake and withPermitsOrElse never wait`() {
        val program: Effect<List<Any>, Busy> = effect {
            val printer = Semaphore.make(1).bind()
            val first = printer.tryTake().bind()
            val second = printer.tryTake().bind()
            val label = printer.withPermitsOrElse(1, Effect.success("printed"), Effect.fail(Busy)).result().bind()
            listOf(first, second, label)
        }

        assertEquals(Success(listOf<Any>(true, false, Failure(Busy))), runtime.runSync(program))
    }

    @Test
    fun `a bounded queue hands items over in order`() {
        val program: Effect<List<String>, Nothing> = effect {
            val orders = Queue.bounded<String>(10).bind()
            orders.offer("order-1").bind()
            orders.offer("order-2").bind()
            listOf(orders.take().bind(), orders.take().bind())
        }

        assertEquals(Success(listOf("order-1", "order-2")), runtime.runSync(program))
    }

    @Test
    fun `a full bounded queue makes the producer wait`() {
        val program: Effect<List<String>, Nothing> = effect {
            val orders = Queue.bounded<String>(1).bind()
            val producer = orders.offerAll(listOf("order-1", "order-2", "order-3")).fork().bind()
            val taken = Effect.forEach(1..3) { orders.take() }.bind()
            producer.join().bind()
            taken
        }

        assertEquals(Success(listOf("order-1", "order-2", "order-3")), runtime.runSync(program))
    }

    @Test
    fun `a dropping queue refuses new items when full`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val alerts = Queue.dropping<String>(2).bind()
            val accepted = alerts.offerAll(listOf("disk 80%", "disk 90%")).bind()
            val refused = alerts.offer("disk 95%").bind()
            listOf(accepted, refused, alerts.takeAll().bind())
        }

        assertEquals(Success(listOf<Any>(true, false, listOf("disk 80%", "disk 90%"))), runtime.runSync(program))
    }

    @Test
    fun `a sliding queue drops its oldest item`() {
        val program: Effect<List<String>, Nothing> = effect {
            val prices = Queue.sliding<String>(2).bind()
            prices.offerAll(listOf("kettle 25.00", "kettle 24.00", "kettle 23.50")).bind()
            prices.takeAll().bind()
        }

        assertEquals(Success(listOf("kettle 24.00", "kettle 23.50")), runtime.runSync(program))
    }

    @Test
    fun `an unbounded queue has no capacity`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val emails = Queue.unbounded<Int>().bind()
            emails.offerAll(1..10_000).bind()
            val size = emails.size().bind()
            val batch = emails.takeUpTo(3).bind()
            listOf(size, batch, emails.size().bind())
        }

        assertEquals(Success(listOf<Any>(10_000, listOf(1, 2, 3), 9_997)), runtime.runSync(program))
    }

    @Test
    fun `poll takes an item without waiting`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val orders = Queue.bounded<String>(10).bind()
            val before = orders.poll().bind()
            orders.offer("order-1").bind()
            listOf(before, orders.poll().bind())
        }

        assertEquals(Success(listOf<Any>(Failure(Queue.Empty), Success("order-1"))), runtime.runSync(program))
    }

    @Test
    fun `shutdown interrupts the fibers that wait`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val orders = Queue.bounded<String>(10).bind()
            val worker = orders.take().fork().bind()
            orders.shutdown().bind()
            listOf(worker.await().bind(), orders.isShutdown().bind())
        }

        val (workerExit, shut) = expectSuccess(runtime.runSync(program))

        assertTrue(assertIs<Exit.Failure<Nothing>>(workerExit).cause.hasInterrupts())
        assertEquals(true, shut)
    }

    @Test
    fun `a latch holds fibers until it opens`() {
        val log = CopyOnWriteArrayList<String>()

        val program: Effect<Unit, Nothing> = effect {
            val doorsOpen = Latch.make().bind()
            val shoppers = Effect.forEach(1..3) { n -> doorsOpen.whenOpen(Effect.sync { log += "shopper $n in" }).fork() }.bind()
            log += "doors opening"
            doorsOpen.open().bind()
            Effect.forEach(shoppers) { it.join() }.bind()
            doorsOpen.await().bind()
        }

        runtime.runSync(program)

        assertEquals("doors opening", log.first())
        assertEquals(setOf("shopper 1 in", "shopper 2 in", "shopper 3 in"), log.drop(1).toSet())
    }

    @Test
    fun `close makes a latch wait again`() {
        val log = CopyOnWriteArrayList<String>()

        val program: Effect<Unit, Nothing> = effect {
            val doorsOpen = Latch.make().bind()
            doorsOpen.open().bind()
            doorsOpen.close().bind()
            val lateShopper = doorsOpen.whenOpen(Effect.sync { log += "late shopper in" }).fork().bind()
            log += "doors closed"
            doorsOpen.open().bind()
            lateShopper.join().bind()
        }

        runtime.runSync(program)

        assertEquals(listOf("doors closed", "late shopper in"), log)
    }
}
