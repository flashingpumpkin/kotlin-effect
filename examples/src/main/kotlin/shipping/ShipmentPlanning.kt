package shipping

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
import java.time.LocalDateTime
import java.time.LocalTime

@JvmInline value class OrderId(val value: String)
@JvmInline value class Sku(val value: String)
@JvmInline value class WarehouseId(val value: String)
@JvmInline value class Carrier(val value: String)
@JvmInline value class Zone(val value: String)
@JvmInline value class Grams(val value: Int)
@JvmInline value class Pence(val value: Long)

data class Line(val sku: Sku, val quantity: Int)
data class Order(val id: OrderId, val lines: List<Line>, val postcode: String, val placedAt: LocalDateTime)
data class Warehouse(val id: WarehouseId, val cutOff: LocalTime, val held: Map<Sku, Int>)
data class Rate(val carrier: Carrier, val zone: Zone, val upTo: Grams, val price: Pence, val transitDays: Long)
data class Quote(val carrier: Carrier, val price: Pence, val transitDays: Long)

sealed interface PlanningError {
    data object NoWarehouseHoldsTheOrder : PlanningError
    data class UnknownProduct(val sku: Sku) : PlanningError
    data class Undeliverable(val postcode: String) : PlanningError
    data class NoCarrier(val zone: Zone, val weight: Grams) : PlanningError
}

data class Demand(val lines: List<Line>, val warehouses: List<Warehouse>)
data class Contents(val lines: List<Line>, val weights: Map<Sku, Grams>)
data class Destination(val postcode: String, val zones: Map<String, Zone>)
data class Parcel(val weight: Grams, val zone: Zone, val rates: List<Rate>)
data class Handover(val placedAt: LocalDateTime, val cutOff: LocalTime)
data class Journey(val dispatch: LocalDate, val transitDays: Long)

fun chooseWarehouse(demand: Demand): Result<Warehouse, PlanningError> =
    demand.warehouses.firstOrNull { warehouse -> demand.lines.all { (warehouse.held[it.sku] ?: 0) >= it.quantity } }
        ?.let { Success(it) }
        ?: Failure(PlanningError.NoWarehouseHoldsTheOrder)

fun parcelWeight(contents: Contents): Result<Grams, PlanningError> =
    contents.lines.firstOrNull { it.sku !in contents.weights }
        ?.let { Failure(PlanningError.UnknownProduct(it.sku)) }
        ?: Success(Grams(contents.lines.sumOf { contents.weights.getValue(it.sku).value * it.quantity }))

fun deliveryZone(destination: Destination): Result<Zone, PlanningError> =
    destination.zones[destination.postcode.takeWhile { it.isLetter() }]
        ?.let { Success(it) }
        ?: Failure(PlanningError.Undeliverable(destination.postcode))

fun cheapestCarrier(parcel: Parcel): Result<Quote, PlanningError> =
    parcel.rates.filter { it.zone == parcel.zone && it.upTo.value >= parcel.weight.value }
        .minByOrNull { it.price.value }
        ?.let { Success(Quote(it.carrier, it.price, it.transitDays)) }
        ?: Failure(PlanningError.NoCarrier(parcel.zone, parcel.weight))

fun dispatchDay(handover: Handover): Result<LocalDate, Nothing> =
    Success(handover.placedAt.toLocalDate().plusDays(if (handover.placedAt.toLocalTime() <= handover.cutOff) 0 else 1))

fun deliveryDay(journey: Journey): Result<LocalDate, Nothing> = Success(journey.dispatch.plusDays(journey.transitDays))

fun <S, In, Out, E> step(read: (S) -> In, compute: (In) -> Result<Out, E>): (S) -> Effect<Out, E> =
    { state -> Effect.defer { Effect.fromResult(compute(read(state))) } }

data class Loaded(val order: Order, val warehouses: List<Warehouse>, val weights: Map<Sku, Grams>, val zones: Map<String, Zone>, val rates: List<Rate>)
data class Sized(val warehouse: Warehouse, val weight: Grams, val zone: Zone, val placedAt: LocalDateTime, val rates: List<Rate>)
data class Routed(val warehouse: WarehouseId, val quote: Quote, val dispatch: LocalDate)
data class ShipmentPlan(val warehouse: WarehouseId, val carrier: Carrier, val cost: Pence, val dispatch: LocalDate, val delivery: LocalDate)

private val warehouse = step({ s: Loaded -> Demand(s.order.lines, s.warehouses) }, ::chooseWarehouse)
private val weight = step({ s: Loaded -> Contents(s.order.lines, s.weights) }, ::parcelWeight)
private val zone = step({ s: Loaded -> Destination(s.order.postcode, s.zones) }, ::deliveryZone)
private val carrier = step({ s: Sized -> Parcel(s.weight, s.zone, s.rates) }, ::cheapestCarrier)
private val dispatch = step({ s: Sized -> Handover(s.placedAt, s.warehouse.cutOff) }, ::dispatchDay)
private val delivery = step({ s: Routed -> Journey(s.dispatch, s.quote.transitDays) }, ::deliveryDay)

fun size(loaded: Loaded): Effect<Sized, PlanningError> =
    Effect.all(warehouse(loaded), weight(loaded), zone(loaded), Concurrency.Unbounded) { warehouse, weight, zone ->
        Sized(warehouse, weight, zone, loaded.order.placedAt, loaded.rates)
    }

fun route(sized: Sized): Effect<Routed, PlanningError> =
    Effect.all(carrier(sized), dispatch(sized), Concurrency.Unbounded) { quote, dispatch ->
        Routed(sized.warehouse.id, quote, dispatch)
    }

fun promise(routed: Routed): Effect<ShipmentPlan, PlanningError> =
    delivery(routed).map { ShipmentPlan(routed.warehouse, routed.quote.carrier, routed.quote.price, routed.dispatch, it) }

fun shipmentPlan(loaded: Loaded): Effect<ShipmentPlan, PlanningError> = size(loaded).flatMap(::route).flatMap(::promise)

interface Orders { fun find(id: OrderId): Effect<Order, Nothing> }
interface Warehouses {
    fun stocking(skus: List<Sku>): Effect<List<Warehouse>, Nothing>
    fun reserve(warehouse: WarehouseId, lines: List<Line>): Effect<Unit, Nothing>
}
interface Catalogue { fun weights(skus: List<Sku>): Effect<Map<Sku, Grams>, Nothing> }
interface Carriers {
    fun zones(): Effect<Map<String, Zone>, Nothing>
    fun rates(): Effect<List<Rate>, Nothing>
}
interface Shipments { fun save(order: OrderId, plan: ShipmentPlan): Effect<ShipmentPlan, Nothing> }

class PlanShipment(
    private val orders: Orders,
    private val warehouses: Warehouses,
    private val catalogue: Catalogue,
    private val carriers: Carriers,
    private val shipments: Shipments,
) {
    fun handle(id: OrderId): Effect<ShipmentPlan, PlanningError> = effect {
        val order = orders.find(id).bind()
        val skus = order.lines.map { it.sku }
        val loaded = Effect.all(
            warehouses.stocking(skus), catalogue.weights(skus), carriers.zones(), carriers.rates(),
            Concurrency.Unbounded,
        ) { stock, weights, zones, rates -> Loaded(order, stock, weights, zones, rates) }.bind()

        val plan = shipmentPlan(loaded).bind()

        warehouses.reserve(plan.warehouse, order.lines).bind()
        shipments.save(order.id, plan).bind()
    }
}
