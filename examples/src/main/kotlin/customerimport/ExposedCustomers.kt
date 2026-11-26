package customerimport

import dev.forkhandles.result4k.map
import dev.forkhandles.result4k.recover
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.and
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.forEach
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

class CustomerTable : Table("customers") {
    val id = varchar("id", 64)
    val version = integer("version")
    val email = varchar("email", 320).uniqueIndex()
    val name = varchar("name", 200)
    val phone = varchar("phone", 50)
    val externalId = varchar("external_id", 64).nullable().uniqueIndex()
    val syncedAt = long("synced_at").nullable()
    override val primaryKey = PrimaryKey(id)
}

class CursorTable : Table("import_cursor") {
    val name = varchar("name", 64)
    val since = long("since")
    override val primaryKey = PrimaryKey(name)
}

class ExposedCustomers(private val exposed: ExposedEffects, private val table: CustomerTable) : Customers {
    override fun matching(externalIds: Set<ExternalId>, emails: Set<Email>): Effect<List<Customer>, Nothing> = exposed.query {
        table.selectAll()
            .where { (table.email inList emails.map { it.value }) or (table.externalId inList externalIds.map { it.value }) }
            .map(::customer)
    }

    override fun apply(plan: ImportPlan): Effect<Unit, ImportError> = exposed.transactional(
        effect {
            val stale = exposed.query { plan.updates.count { update(it) == 0 } }.bind()
            if (stale > 0) Effect.fail(ImportError.Conflict).bind()
            exposed.attempt(::conflictOrDefect) { plan.creates.forEach(::insert) }.bind()
        },
    )

    private fun update(customer: Customer): Int =
        table.update({ (table.id eq customer.id.value) and (table.version eq customer.version) }) {
            it[version] = customer.version + 1
            write(it, customer.profile)
        }

    private fun insert(profile: CustomerProfile) {
        table.insert {
            it[id] = UUID.randomUUID().toString()
            it[version] = 1
            write(it, profile)
        }
    }

    private fun write(row: UpdateBuilder<*>, profile: CustomerProfile) {
        row[table.email] = profile.email.value
        row[table.name] = profile.name
        row[table.phone] = profile.phone
        when (val link = profile.link) {
            Link.Unlinked -> {
                row[table.externalId] = null
                row[table.syncedAt] = null
            }
            is Link.Linked -> {
                row[table.externalId] = link.externalId.value
                row[table.syncedAt] = link.syncedAt.toEpochMilli()
            }
        }
    }

    private fun customer(row: ResultRow): Customer {
        val externalId = row[table.externalId]
        val syncedAt = row[table.syncedAt]
        val link = if (externalId != null && syncedAt != null) Link.Linked(ExternalId(externalId), Instant.ofEpochMilli(syncedAt)) else Link.Unlinked
        val email = Email.parse(row[table.email]).recover { error("a stored email is invalid: ${row[table.email]}") }
        return Customer(CustomerId(row[table.id]), row[table.version], CustomerProfile(email, row[table.name], row[table.phone], link))
    }

    private fun conflictOrDefect(thrown: Throwable): ImportError =
        if (generateSequence(thrown) { it.cause }.any { it is SQLException && it.sqlState == UNIQUE_VIOLATION }) ImportError.Conflict else throw thrown

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
    }
}

class ExposedImportCursor(private val exposed: ExposedEffects, private val table: CursorTable) : ImportCursor {
    override fun read(): Effect<Instant, Nothing> = exposed.query {
        table.selectAll().where { table.name eq NAME }.map { Instant.ofEpochMilli(it[table.since]) }.firstOrNull() ?: Instant.EPOCH
    }

    override fun advance(to: Instant): Effect<Unit, Nothing> = exposed.query {
        val moved = table.update({ table.name eq NAME }) { it[since] = to.toEpochMilli() }
        if (moved == 0) {
            table.insert {
                it[name] = NAME
                it[since] = to.toEpochMilli()
            }
        }
    }

    private companion object {
        const val NAME = "customers"
    }
}

class ExposedTransactions(private val exposed: ExposedEffects) : Transactions {
    override fun <A, E> inTransaction(effect: Effect<A, E>): Effect<A, E> = exposed.transactional(effect)
}
