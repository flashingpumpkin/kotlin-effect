package shop.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.flatMap
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.minus
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import shop.CheckoutError
import shop.Inventory
import shop.PricedLine
import shop.Quantity
import shop.Reservation
import shop.Sku

class ExposedInventory(private val exposed: ExposedEffects, tables: ShopTables) : Inventory {
    private val stock = tables.stock

    fun restock(levels: Map<Sku, Quantity>): Effect<Unit, Nothing> = exposed.query {
        levels.forEach { (sku, quantity) ->
            stock.upsert {
                it[stock.sku] = sku.value
                it[stock.available] = quantity.value
            }
        }
    }

    fun available(sku: Sku): Effect<Quantity, Nothing> =
        exposed.query { stock.selectAll().where { stock.sku eq sku.value }.map { it[stock.available] }.sum() }.map(::Quantity)

    override fun reserve(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock> =
        exposed.query {
            stock.update({ (stock.sku eq line.sku.value) and (stock.available greaterEq line.quantity.value) }) {
                it[stock.available] = stock.available - line.quantity.value
            }
        }.flatMap { taken ->
            if (taken == 1) Effect.success(Reservation(line.sku, line.quantity)) else Effect.fail(CheckoutError.OutOfStock(line.sku))
        }

    override fun release(reservation: Reservation): Effect<Unit, Nothing> = exposed.query {
        stock.update({ stock.sku eq reservation.sku.value }) { it[stock.available] = stock.available + reservation.quantity.value }
    }.asUnit()
}
