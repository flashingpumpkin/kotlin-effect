package shipping

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class ShipmentPlanTest {
    private val kettle = Sku("kettle")
    private val toaster = Sku("toaster")
    private val scotland = Zone("scotland")
    private val leeds = Warehouse(WarehouseId("leeds"), LocalTime.of(16, 0), mapOf(kettle to 5))
    private val bristol = Warehouse(WarehouseId("bristol"), LocalTime.of(14, 0), mapOf(kettle to 3, toaster to 2))
    private val weights = mapOf(kettle to Grams(1_200), toaster to Grams(1_500))
    private val zones = mapOf("EH" to scotland)
    private val rates = listOf(
        Rate(Carrier("swift"), scotland, Grams(5_000), Pence(899), transitDays = 1),
        Rate(Carrier("parcelo"), scotland, Grams(2_000), Pence(399), transitDays = 3),
        Rate(Carrier("parcelo"), scotland, Grams(10_000), Pence(649), transitDays = 3),
    )
    private val placedAt = LocalDateTime.of(2026, 11, 25, 15, 30)
    private val expected = ShipmentPlan(
        WarehouseId("bristol"), Carrier("parcelo"), Pence(649), LocalDate.of(2026, 11, 26), LocalDate.of(2026, 11, 29),
    )
    private val saved = mutableListOf<ShipmentPlan>()
    private val reserved = mutableListOf<WarehouseId>()

    private fun order(postcode: String) = Order(OrderId("o-1"), listOf(Line(kettle, 2), Line(toaster, 1)), postcode, placedAt)

    private fun useCase(order: Order, reads: CountDownLatch = CountDownLatch(0)): PlanShipment {
        fun <A> together(value: A): Effect<A, Nothing> = Effect.sync {
            reads.countDown()
            check(reads.await(5, TimeUnit.SECONDS)) { "the reads did not overlap" }
            value
        }
        return PlanShipment(
            object : Orders { override fun find(id: OrderId) = Effect.success(order) },
            object : Warehouses {
                override fun stocking(skus: List<Sku>) = together(listOf(leeds, bristol))
                override fun reserve(warehouse: WarehouseId, lines: List<Line>) = Effect.sync { reserved += warehouse; Unit }
            },
            object : Catalogue { override fun weights(skus: List<Sku>) = together(weights) },
            object : Carriers {
                override fun zones() = together(zones)
                override fun rates() = together(rates)
            },
            object : Shipments { override fun save(order: OrderId, plan: ShipmentPlan) = Effect.sync { saved += plan; plan } },
        )
    }

    @Test
    fun `the core is tested with plain calls`() {
        assertEquals(Success(bristol), chooseWarehouse(Demand(order("EH1 1AA").lines, listOf(leeds, bristol))))
        assertEquals(Failure(PlanningError.NoWarehouseHoldsTheOrder), chooseWarehouse(Demand(order("EH1 1AA").lines, listOf(leeds))))
        assertEquals(Success(Grams(3_900)), parcelWeight(Contents(order("EH1 1AA").lines, weights)))
        assertEquals(Failure(PlanningError.NoCarrier(scotland, Grams(12_000))), cheapestCarrier(Parcel(Grams(12_000), scotland, rates)))
        assertEquals(Success(LocalDate.of(2026, 11, 25)), dispatchDay(Handover(placedAt, LocalTime.of(16, 0))))
    }

    @Test
    fun `the plan runs on a value with no ports`() {
        val loaded = Loaded(order("EH1 1AA"), listOf(leeds, bristol), weights, zones, rates)

        assertEquals(Success(expected), EffectRuntime.create().runSync(shipmentPlan(loaded)))
    }

    @Test
    fun `the shell reads together, computes and writes`() {
        val result = EffectRuntime.create().runSync(useCase(order("EH1 1AA"), reads = CountDownLatch(4)).handle(OrderId("o-1")))

        assertEquals(Success(expected), result)
        assertEquals(listOf(expected), saved)
        assertEquals(listOf(WarehouseId("bristol")), reserved)
    }

    @Test
    fun `a failed step writes nothing`() {
        val result = EffectRuntime.create().runSync(useCase(order("ZZ9 9ZZ")).handle(OrderId("o-1")))

        assertEquals(Failure(PlanningError.Undeliverable("ZZ9 9ZZ")), result)
        assertEquals(emptyList(), saved)
        assertEquals(emptyList(), reserved)
    }
}
