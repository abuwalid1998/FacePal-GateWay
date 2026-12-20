package example.facepal.transactionengine.integrations

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * FacePal's own status for banks (stage Y; techstack "Status for banks"; ADR-0056): notices that
 * FacePal operations commit to platform/status/notices.yaml, mounted into the engine. Each active
 * notice for a bank becomes a `facepal` row on its Integrations page, next to what the engine
 * measured. A notice carries codes only (state, start, end, banks), never text, so nothing typed
 * into the file reaches a bank's screen. The file is read on each call: it is small, and a change
 * synced by Argo CD shows without a restart. A file that does not parse fails the request loudly
 * rather than hiding a notice.
 */
class StatusNotices(private val file: Path?) {
    private data class Notice(val id: String, val state: String, val since: Instant, val until: Instant?, val banks: Set<String>)

    fun rows(bank: String, now: Instant): List<Map<String, Any?>> {
        val active = load().filter {
            (ALL in it.banks || bank in it.banks) &&
                !now.isBefore(it.since) &&
                (it.until == null || now.isBefore(it.until))
        }
        val worst = active.minWithOrNull(compareBy<Notice> { RANK.indexOf(it.state) }.thenByDescending { it.since }) ?: return emptyList()
        return listOf(
            linkedMapOf(
                "service" to SERVICE,
                "state" to worst.state,
                "since" to worst.since.toString(),
                "error_rate" to "0.0000",
                "answers" to 0,
                "checked_at" to now.toString(),
            ),
        )
    }

    private fun load(): List<Notice> {
        if (file == null || !Files.exists(file)) return emptyList()
        val root = YAML.readTree(file.toFile()) ?: return emptyList()
        val list = root.get("notices") ?: return emptyList()
        require(list.isArray) { "notices must be a list" }
        return list.map(::notice)
    }

    private fun notice(n: JsonNode): Notice {
        val unknown = n.fieldNames().asSequence().toSet() - FIELDS
        require(unknown.isEmpty()) { "a notice has codes only; unknown fields $unknown" }
        val id = n.get("id")?.asText().orEmpty()
        require(ID.matches(id)) { "a notice needs an id like ntc-001" }
        val state = n.get("state")?.asText().orEmpty()
        require(state in RANK) { "notice $id: state must be one of $RANK" }
        val since = time(n.get("since"), id, "since") ?: throw IllegalArgumentException("notice $id: since is required")
        val until = time(n.get("until"), id, "until")
        require(until == null || until.isAfter(since)) { "notice $id: until must be after since" }
        val banks = n.get("banks")?.map { it.asText() }?.toSet().orEmpty()
        require(banks.isNotEmpty() && banks.all { it == ALL || BANK.matches(it) }) { "notice $id: banks must name tenants or all" }
        return Notice(id, state, since, until, banks)
    }

    private fun time(v: JsonNode?, id: String, field: String): Instant? {
        if (v == null || v.isNull) return null
        return try {
            Instant.parse(v.asText())
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("notice $id: $field is not a UTC timestamp")
        }
    }

    companion object {
        const val SERVICE = "facepal"
        private const val ALL = "all"

        /** Worst first: of two active notices, the worse one shows. */
        private val RANK = listOf("DOWN", "DEGRADED", "MAINTENANCE")
        private val FIELDS = setOf("id", "state", "since", "until", "banks")
        private val ID = Regex("^ntc-[a-z0-9-]{1,40}$")
        private val BANK = Regex("^[a-z0-9]{2,40}$")
        private val YAML = YAMLMapper()
    }
}
