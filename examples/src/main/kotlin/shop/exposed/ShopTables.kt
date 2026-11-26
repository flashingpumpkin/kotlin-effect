package shop.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.exposed.ExposedEffects
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.jdbc.SchemaUtils

class ProductsTable : Table("products") {
    val sku = varchar("sku", 64)
    val unitPrice = long("unit_price")
    override val primaryKey = PrimaryKey(sku)
}

class StockTable : Table("stock") {
    val sku = varchar("sku", 64)
    val available = integer("available").check { it greaterEq 0 }
    override val primaryKey = PrimaryKey(sku)
}

class BlockedCustomersTable : Table("blocked_customers") {
    val customer = varchar("customer", 64)
    override val primaryKey = PrimaryKey(customer)
}

class OrdersTable : Table("orders") {
    val id = varchar("id", 64)
    val customer = varchar("customer", 64)
    val state = enumerationByName<StoredState>("state", 16)
    val payment = varchar("payment", 64)
    val charged = long("charged")
    override val primaryKey = PrimaryKey(id)
}

class OrderReservationsTable(orders: OrdersTable) : Table("order_reservations") {
    val order = varchar("order_id", 64).references(orders.id)
    val position = integer("position")
    val sku = varchar("sku", 64)
    val quantity = integer("quantity")
    override val primaryKey = PrimaryKey(order, position)
}

class OrderRefundsTable(orders: OrdersTable) : Table("order_refunds") {
    val order = varchar("order_id", 64).references(orders.id)
    val payment = varchar("payment", 64)
    val amount = long("amount")
    override val primaryKey = PrimaryKey(order)
}

class OrderEventsTable : Table("order_events") {
    val id = varchar("id", 96)
    val order = varchar("order_id", 64)
    val kind = enumerationByName<OrderEventKind>("kind", 16)
    val amount = long("amount")
    override val primaryKey = PrimaryKey(id)
}

enum class StoredState { Paid, Refunded }

class ShopTables {
    val products = ProductsTable()
    val stock = StockTable()
    val blockedCustomers = BlockedCustomersTable()
    val orders = OrdersTable()
    val reservations = OrderReservationsTable(orders)
    val refunds = OrderRefundsTable(orders)
    val events = OrderEventsTable()

    fun create(exposed: ExposedEffects): Effect<Unit, Nothing> =
        exposed.query { SchemaUtils.create(products, stock, blockedCustomers, orders, reservations, refunds, events) }
}
