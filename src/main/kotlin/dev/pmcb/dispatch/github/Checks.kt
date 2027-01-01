package dev.pmcb.dispatch.github

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlin.time.Instant

internal const val OWN_STATUS = "dispatch/state"

internal enum class CheckResult { PASSED, NEUTRAL, SKIPPED, RUNNING, FAILED }

@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class Check(
    @JsonNames("context") val name: String,
    @JsonNames("startedAt", "createdAt") val at: Instant?,
    @JsonNames("conclusion", "state") private val outcome: String?,
    @SerialName("status") private val progress: String? = null,
    @SerialName("checkSuite") val origin: JsonElement? = null,
    val description: String? = null,
) {
    val isStatus: Boolean get() = progress == null
    val result: CheckResult
        get() =
            when (if (isStatus || progress == "COMPLETED") outcome else "PENDING") {
                "SUCCESS" -> CheckResult.PASSED
                "NEUTRAL" -> CheckResult.NEUTRAL
                "SKIPPED" -> CheckResult.SKIPPED
                "PENDING", "EXPECTED" -> CheckResult.RUNNING
                else -> CheckResult.FAILED
            }
}

@Serializable
internal data class CheckedCommit(val oid: String, val statusCheckRollup: Rollup?, val status: OwnStatus? = null) {
    @Serializable
    data class OwnStatus(val context: Check?)

    @Serializable
    data class Rollup(val contexts: Connection<Check>)
}

internal class Checks(checked: CheckedCommit?) {
    private val contexts = checked?.statusCheckRollup?.contexts ?: Connection(emptyList())
    val commit: String? = checked?.oid
    val ownStatus: Check? = checked?.status?.context
    val isComplete: Boolean = contexts.isComplete
    val statuses: List<Check> = contexts.nodes.filter { it.isStatus }
    val runs: List<Check> = contexts.nodes.filterNot { it.isStatus && it.name == OWN_STATUS }
    val newest: List<Check> =
        runs.filter { it.result != CheckResult.SKIPPED }.groupBy { it.name to it.origin }.values
            .mapNotNull { sameCheck -> sameCheck.sortedBy { it.at }.lastOrNull() }
}
