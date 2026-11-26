package shop.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.flatMap
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import org.slf4j.LoggerFactory
import shop.CheckoutError
import shop.CustomerId
import shop.FraudScreen
import shop.Money

class ExposedFraudScreen(private val exposed: ExposedEffects, tables: ShopTables, private val ceiling: Money) : FraudScreen {
    private val blocked = tables.blockedCustomers
    private val log = LoggerFactory.getLogger(ExposedFraudScreen::class.java)

    fun block(customer: CustomerId): Effect<Unit, Nothing> =
        exposed.query { blocked.upsert { it[blocked.customer] = customer.value } }.asUnit()

    override fun clear(customer: CustomerId, amount: Money): Effect<Unit, CheckoutError.FraudSuspected> =
        Effect.sync { log.info("Screening a basket of {} minor units", amount.minorUnits) }
            .andThen(exposed.query { blocked.selectAll().where { blocked.customer eq customer.value }.count() })
            .flatMap { listed -> if (listed > 0 || amount.minorUnits > ceiling.minorUnits) Effect.fail(CheckoutError.FraudSuspected(customer)) else Effect.unit }
}
