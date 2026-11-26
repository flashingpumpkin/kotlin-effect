package customerimport

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.flatMap
import dev.forkhandles.result4k.map
import dev.forkhandles.result4k.mapFailure
import io.effectivelabs.effect.flatMap
import java.time.Instant

@JvmInline value class CustomerId(val value: String)
@JvmInline value class ExternalId(val value: String)

@JvmInline value class Email private constructor(val value: String) {
    companion object {
        private val shape = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

        fun parse(raw: String): Result<Email, RejectionReason> =
            raw.trim().lowercase().let { if (shape.matches(it)) Success(Email(it)) else Failure(RejectionReason.InvalidEmail(raw)) }
    }
}

sealed interface RejectionReason {
    data object MissingExternalId : RejectionReason
    data class InvalidEmail(val raw: String) : RejectionReason
}

data class Rejected(val record: ProviderRecord, val reason: RejectionReason)

data class ProviderRecord(val externalId: String, val email: String, val name: String, val phone: String, val updatedAt: Instant) {
    fun validated(): Result<Incoming, Rejected> {
        val id: Result<ExternalId, RejectionReason> =
            if (externalId.isBlank()) Failure(RejectionReason.MissingExternalId) else Success(ExternalId(externalId.trim()))
        return id.flatMap { id -> Email.parse(email).map { Incoming(id, it, name.trim(), phone.trim(), updatedAt) } }
            .mapFailure { Rejected(this, it) }
    }
}

data class Incoming(val externalId: ExternalId, val email: Email, val name: String, val phone: String, val updatedAt: Instant)

sealed interface Link {
    fun isTo(externalId: ExternalId): Boolean

    fun covers(incoming: Incoming): Boolean

    data object Unlinked : Link {
        override fun isTo(externalId: ExternalId) = false
        override fun covers(incoming: Incoming) = false
    }

    data class Linked(val externalId: ExternalId, val syncedAt: Instant) : Link {
        override fun isTo(externalId: ExternalId) = this.externalId == externalId
        override fun covers(incoming: Incoming) = isTo(incoming.externalId) && !incoming.updatedAt.isAfter(syncedAt)
    }
}

data class CustomerProfile(val email: Email, val name: String, val phone: String, val link: Link) {
    fun merged(incoming: Incoming): CustomerProfile =
        if (link.covers(incoming)) this
        else CustomerProfile(incoming.email, incoming.name.ifBlank { name }, incoming.phone.ifBlank { phone }, Link.Linked(incoming.externalId, incoming.updatedAt))

    companion object {
        fun from(incoming: Incoming) = CustomerProfile(incoming.email, incoming.name, incoming.phone, Link.Linked(incoming.externalId, incoming.updatedAt))
    }
}

data class Customer(val id: CustomerId, val version: Int, val profile: CustomerProfile)

data class ImportPlan(
    val creates: List<CustomerProfile>,
    val updates: List<Customer>,
    val unchanged: Int,
    val ambiguous: List<Incoming>,
    val rejected: List<Rejected>,
)

class Directory private constructor(private val entries: List<Entry>, private val unchanged: Int, private val ambiguous: List<Incoming>) {
    constructor(customers: List<Customer>) : this(customers.map { Entry.Stored(it, it.profile) }, 0, emptyList())

    fun absorb(incoming: Incoming): Directory {
        val linked = entries.firstOrNull { it.profile.link.isTo(incoming.externalId) }
        val sameEmail = entries.firstOrNull { it.profile.email == incoming.email }
        val target = linked ?: sameEmail
        return when {
            target == null -> Directory(entries + Entry.Draft(CustomerProfile.from(incoming)), unchanged, ambiguous)
            sameEmail != null && sameEmail != target -> Directory(entries, unchanged, ambiguous + incoming)
            linked == null && target.profile.link is Link.Linked -> Directory(entries, unchanged, ambiguous + incoming)
            target.profile.merged(incoming) == target.profile -> Directory(entries, unchanged + 1, ambiguous)
            else -> Directory(entries.map { if (it == target) it.with(target.profile.merged(incoming)) else it }, unchanged, ambiguous)
        }
    }

    fun plan(rejected: List<Rejected>): ImportPlan = ImportPlan(
        creates = entries.filterIsInstance<Entry.Draft>().map { it.profile },
        updates = entries.filterIsInstance<Entry.Stored>().filter { it.changed }.map { it.customer.copy(profile = it.profile) },
        unchanged = unchanged,
        ambiguous = ambiguous,
        rejected = rejected,
    )

    private sealed interface Entry {
        val profile: CustomerProfile

        fun with(profile: CustomerProfile): Entry

        data class Stored(val customer: Customer, override val profile: CustomerProfile) : Entry {
            val changed: Boolean get() = profile != customer.profile
            override fun with(profile: CustomerProfile) = copy(profile = profile)
        }

        data class Draft(override val profile: CustomerProfile) : Entry {
            override fun with(profile: CustomerProfile) = Draft(profile)
        }
    }
}

class ImportBatch(private val records: List<ProviderRecord>) {
    private val validated = records.map { it.validated() }
    private val incoming: List<Incoming> = validated.filterIsInstance<Success<Incoming>>().map { it.value }
    private val rejected: List<Rejected> = validated.filterIsInstance<Failure<Rejected>>().map { it.reason }

    val externalIds: Set<ExternalId> get() = incoming.map { it.externalId }.toSet()
    val emails: Set<Email> get() = incoming.map { it.email }.toSet()

    fun plannedAgainst(directory: Directory): ImportPlan = incoming.fold(directory) { current, record -> current.absorb(record) }.plan(rejected)

    fun cursorAfter(current: Instant): Instant = records.fold(current) { latest, record -> maxOf(latest, record.updatedAt) }
}
