package io.effectivelabs.effect.exposed

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.test.TestRuntime
import org.h2.jdbcx.JdbcDataSource
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExposedAutoConfigurationTest {
    private class Notes : Table("notes") {
        val id = varchar("id", 64)
        override val primaryKey = PrimaryKey(id)
    }

    private data object Refused

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ExposedDatabaseAutoConfiguration::class.java, ExposedEffectsAutoConfiguration::class.java))

    private fun h2Url(): String = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"

    @Test
    fun `properties alone give a database and effects that round-trip a query`() {
        runner.withPropertyValues("effect.exposed.url=${h2Url()}", "effect.exposed.driver=org.h2.Driver").run { context ->
            val exposed = context.getBean(ExposedEffects::class.java)

            val answer = TestRuntime.create().runSync(exposed.query { exec("select 41 + 1") { rows -> rows.next(); rows.getInt(1) } })

            assertTrue(context.containsBean("exposedDatabaseFromProperties"))
            assertEquals(Success(42), answer)
        }
    }

    @Test
    fun `an application DataSource is used in preference to the properties`() {
        val name = "jdbc:h2:mem:${UUID.randomUUID()}"
        runner
            .withPropertyValues("effect.exposed.url=${h2Url()}")
            .withBean(DataSource::class.java, { JdbcDataSource().apply { setURL("$name;DB_CLOSE_DELAY=-1") } })
            .run { context ->
                assertTrue(context.containsBean("exposedDatabaseFromDataSource"))
                assertEquals(name, context.getBean(Database::class.java).url)
            }
    }

    @Test
    fun `an application Database wins`() {
        val database = Database.connect(h2Url(), "org.h2.Driver")
        runner
            .withPropertyValues("effect.exposed.url=${h2Url()}")
            .withBean(Database::class.java, { database })
            .run { context ->
                assertSame(database, context.getBean(Database::class.java))
                assertTrue(context.containsBean("exposedEffects"))
            }
    }

    @Test
    fun `without properties or a DataSource there is no database, no effects and no startup failure`() {
        runner.run { context ->
            assertEquals(null, context.startupFailure)
            assertTrue(context.getBeansOfType(Database::class.java).isEmpty())
            assertTrue(context.getBeansOfType(ExposedEffects::class.java).isEmpty())
        }
    }

    @Test
    fun `starts and commits or rolls back without Spring transaction or JDBC support on the classpath`() {
        runner
            .withClassLoader(FilteredClassLoader("org.springframework.transaction", "org.springframework.jdbc"))
            .withPropertyValues("effect.exposed.url=${h2Url()}")
            .run { context ->
                val exposed = context.getBean(ExposedEffects::class.java)
                val notes = Notes()
                val runtime = TestRuntime.create()
                fun write(id: String): Effect<Unit, Nothing> = exposed.query { notes.insert { it[notes.id] = id } }.asUnit()

                runtime.runSync(exposed.query { SchemaUtils.create(notes) })
                val committed = runtime.runSync(exposed.transactional(write("kept")))
                val rolledBack = runtime.runSync(exposed.transactional(write("dropped").andThen(Effect.fail(Refused))))
                val stored = runtime.runSync(exposed.query { notes.selectAll().map { it[notes.id] } })

                assertEquals(null, context.startupFailure)
                assertEquals(Success(Unit), committed)
                assertEquals(Failure(Refused), rolledBack)
                assertEquals(Success(listOf("kept")), stored)
                assertFalse(runCatching { Class.forName("org.springframework.transaction.PlatformTransactionManager", false, context.classLoader) }.isSuccess)
            }
    }
}
