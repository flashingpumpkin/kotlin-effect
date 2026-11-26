package shop.exposed

import dev.forkhandles.result4k.Failure
import org.junit.jupiter.api.Test
import shop.CheckoutError
import shop.CustomerId
import shop.Money
import kotlin.test.assertEquals

class ExposedFraudScreenTest {
    private val mallory = CustomerId("cus_mallory")

    @Test
    fun `refuses a blocked customer`() {
        val database = ShopDatabase()
        val screen = ExposedFraudScreen(database.exposed, database.tables, Money(100_000))
        database.runtime.runSync(screen.block(mallory))

        assertEquals(Failure(CheckoutError.FraudSuspected(mallory)), database.runtime.runSync(screen.clear(mallory, Money(500))))
    }

    @Test
    fun `refuses a basket above the ceiling`() {
        val database = ShopDatabase()
        val screen = ExposedFraudScreen(database.exposed, database.tables, Money(100_000))
        val ada = CustomerId("cus_ada")

        assertEquals(Failure(CheckoutError.FraudSuspected(ada)), database.runtime.runSync(screen.clear(ada, Money(100_001))))
    }
}
