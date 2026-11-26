package io.effectivelabs.effect.exposed

import io.effectivelabs.effect.durable.QueueStore
import org.jetbrains.exposed.v1.jdbc.Database
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource

/**
 * Provides an Exposed [Database] unless the application defines one: connected to the application's single
 * [DataSource] bean when there is one, otherwise to the database described by the `effect.exposed` properties, and
 * absent when there is neither.
 */
@AutoConfiguration(afterName = ["org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"])
@ConditionalOnClass(Database::class)
@EnableConfigurationProperties(ExposedProperties::class)
public class ExposedDatabaseAutoConfiguration {
    /** Connects Exposed to the application's [DataSource]. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnSingleCandidate(DataSource::class)
    public class FromDataSource {
        /** The database on the application's data source. */
        @Bean
        @ConditionalOnMissingBean
        public fun exposedDatabaseFromDataSource(dataSource: DataSource): Database = Database.connect(dataSource)
    }

    /** Connects Exposed to the database named by `effect.exposed.url`. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(DataSource::class)
    @ConditionalOnProperty(prefix = "effect.exposed", name = ["url"])
    public class FromProperties {
        /** The database that `effect.exposed.url` names. */
        @Bean
        @ConditionalOnMissingBean
        public fun exposedDatabaseFromProperties(properties: ExposedProperties): Database =
            when (val connection = properties.connection()) {
                is ExposedConnection.Configured -> connect(connection)
                ExposedConnection.NotConfigured -> throw IllegalStateException("effect.exposed.url is blank")
            }

        private fun connect(connection: ExposedConnection.Configured): Database = when (val driver = connection.driver) {
            JdbcDriver.FromUrl -> Database.connect(
                url = connection.url.value,
                user = connection.user.value,
                password = connection.password.value,
            )
            is JdbcDriver.Named -> Database.connect(
                url = connection.url.value,
                driver = driver.className,
                user = connection.user.value,
                password = connection.password.value,
            )
        }
    }
}

/** Provides [ExposedEffects] whenever the application context has an Exposed [Database]. */
@AutoConfiguration(after = [ExposedDatabaseAutoConfiguration::class])
@ConditionalOnClass(Database::class)
public class ExposedEffectsAutoConfiguration {
    /** The effects that run on the application's database. */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(Database::class)
    public fun exposedEffects(database: Database): ExposedEffects = ExposedEffects(database)
}

/**
 * Provides the [QueueTable] named by `effect.exposed.queue.table`, unless the application defines one. Without the
 * property there is no table bean.
 */
@AutoConfiguration
@ConditionalOnClass(Database::class)
@EnableConfigurationProperties(ExposedQueueProperties::class)
public class ExposedQueueTableAutoConfiguration {
    /** The table that `effect.exposed.queue.table` names. */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "effect.exposed.queue", name = ["table"])
    public fun exposedQueueTable(properties: ExposedQueueProperties): QueueTable = properties.queueTable()
}

/**
 * Provides an [ExposedQueueStore] as the application's [QueueStore] when the context has [ExposedEffects] and a
 * [QueueTable], whether that table comes from `effect.exposed.queue.table` or from the application. An
 * application-defined [QueueStore] wins. The table itself is not created.
 */
@AutoConfiguration(after = [ExposedEffectsAutoConfiguration::class, ExposedQueueTableAutoConfiguration::class])
@ConditionalOnClass(Database::class)
public class ExposedQueueStoreAutoConfiguration {
    /** The queue store on the application's table. */
    @Bean
    @ConditionalOnMissingBean(QueueStore::class)
    @ConditionalOnBean(value = [ExposedEffects::class, QueueTable::class])
    public fun exposedQueueStore(exposed: ExposedEffects, table: QueueTable): ExposedQueueStore = ExposedQueueStore(exposed, table)
}
