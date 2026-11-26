package shop.exposed

import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.test.TestRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import java.util.UUID

class ShopDatabase(val runtime: EffectRuntime = TestRuntime.create()) {
    val exposed = ExposedEffects(Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver"))
    val tables = ShopTables().also { runtime.runSync(it.create(exposed)) }
}
