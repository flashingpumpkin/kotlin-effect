package io.effectivelabs.effect.exposed

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue

/** Connection settings under `effect.exposed`, used when the application has no `DataSource` bean. */
@ConfigurationProperties("effect.exposed")
public class ExposedProperties(
    @DefaultValue("") private val url: String,
    @DefaultValue("") private val driver: String,
    @DefaultValue("") private val username: String,
    @DefaultValue("") private val password: String,
) {
    /** Parses the bound values. A blank `url` means the connection is not configured. */
    public fun connection(): ExposedConnection = when {
        url.isBlank() -> ExposedConnection.NotConfigured
        else -> ExposedConnection.Configured(
            JdbcUrl.parse(url),
            if (driver.isBlank()) JdbcDriver.FromUrl else JdbcDriver.Named(driver),
            DatabaseUser(username),
            DatabasePassword(password),
        )
    }
}

/**
 * Settings under `effect.exposed.queue`. `table` names the table of the [ExposedQueueStore] that the
 * auto-configuration provides. There is no default name: without it, and without a [QueueTable] bean, no store is
 * provided.
 */
@ConfigurationProperties("effect.exposed.queue")
public class ExposedQueueProperties(@DefaultValue("") private val table: String) {
    /** The table the bound name describes. A blank name is an error. */
    public fun queueTable(): QueueTable {
        require(table.isNotBlank()) { "effect.exposed.queue.table must name a table" }
        return QueueTable(table.trim())
    }
}

/** Whether `effect.exposed` describes a database to connect to. */
public sealed interface ExposedConnection {
    /**
     * The properties describe a database to connect to.
     *
     * @property url The JDBC URL.
     * @property driver The driver to load.
     * @property user The user to connect as.
     * @property password The password of that user.
     */
    public data class Configured(
        val url: JdbcUrl,
        val driver: JdbcDriver,
        val user: DatabaseUser,
        val password: DatabasePassword,
    ) : ExposedConnection

    /** No URL was given. */
    public data object NotConfigured : ExposedConnection
}

/**
 * A JDBC URL, which starts with `jdbc:`.
 *
 * @property value The URL as text.
 */
@JvmInline
public value class JdbcUrl private constructor(public val value: String) {
    /** Parses JDBC URLs. */
    public companion object {
        /** Accepts a `jdbc:` URL and rejects anything else. */
        public fun parse(raw: String): JdbcUrl {
            require(raw.startsWith("jdbc:")) { "effect.exposed.url must be a jdbc: URL" }
            return JdbcUrl(raw)
        }
    }
}

/** The JDBC driver class, or [FromUrl] to let Exposed pick it from the URL. */
public sealed interface JdbcDriver {
    /** Lets Exposed choose the driver from the URL. */
    public data object FromUrl : JdbcDriver

    /**
     * Loads the driver class [className].
     *
     * @property className The fully qualified name of the driver class.
     */
    public data class Named(val className: String) : JdbcDriver
}

/**
 * The name a connection logs in with.
 *
 * @property value The name as text.
 */
@JvmInline
public value class DatabaseUser(public val value: String)

/**
 * The password a connection logs in with. Its text is kept out of `toString`.
 *
 * @property value The password as text.
 */
@JvmInline
public value class DatabasePassword(public val value: String) {
    /** A text that hides the password. */
    override fun toString(): String = "DatabasePassword(****)"
}
