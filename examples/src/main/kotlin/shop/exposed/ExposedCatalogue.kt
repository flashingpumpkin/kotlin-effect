package shop.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.flatMap
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import shop.Catalogue
import shop.Line
import shop.Money
import shop.PricedLine
import shop.Sku
import shop.UnknownSku

class ExposedCatalogue(private val exposed: ExposedEffects, tables: ShopTables) : Catalogue {
    private val products = tables.products

    fun list(prices: Map<Sku, Money>): Effect<Unit, Nothing> = exposed.query {
        prices.forEach { (sku, price) ->
            products.upsert {
                it[products.sku] = sku.value
                it[products.unitPrice] = price.minorUnits
            }
        }
    }

    override fun price(line: Line): Effect<PricedLine, UnknownSku> =
        exposed.query { products.selectAll().where { products.sku eq line.sku.value }.map { it[products.unitPrice] } }
            .flatMap { prices -> Effect.fromNullable(prices.firstOrNull()) { UnknownSku(line.sku) } }
            .map { PricedLine(line.sku, line.quantity, Money(it)) }
}
