@file:UseSerializers(PublicText::class)

package dev.pmcb.dispatch.state

import dev.pmcb.dispatch.github.CommentAnchor
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Instant

private const val TEXT_LIMIT = 5_000
private val gap = Regex("""[\s\p{Cc}]+""")
private val token = Regex("(sk-ant-|gh[a-z]_|github_pat_)[A-Za-z0-9_-]+")

internal fun publicText(text: String, limit: Int): String =
    redacted(text).take(limit).encodeToByteArray().decodeToString()

internal fun publicLines(texts: List<String>): String {
    val whole = redacted(texts.joinToString("\n"))
    if (whole.length <= TEXT_LIMIT) return whole
    val share = TEXT_LIMIT / texts.size - 1
    return texts.joinToString("\n") { publicText(it, share) }
}

internal fun redacted(text: String): String = text.replace(token, "[redacted]")

internal object PublicText : KSerializer<String> by String.serializer() {
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(publicText(value, TEXT_LIMIT))
}

@Serializable
internal sealed interface StateRecord {
    val head: String?
}

@Serializable
internal data class CiNumber(val pullRequest: Int, val number: Int)

@Serializable
internal data class Defect(val place: String?, val comment: CommentAnchor? = null, val isRepeated: Boolean = false)

@Serializable
@SerialName("review")
internal data class Review(
    override val head: String,
    val ci: CiNumber?,
    val defects: Int,
    val isRepeated: Boolean,
    val text: String,
    val found: List<Defect> = emptyList(),
    val at: Instant? = null,
    val verdict: String? = null,
    val model: String? = null,
) : StateRecord {
    val id: Any get() = ci ?: head
}

internal sealed interface ReviewMark : StateRecord

@Serializable
@SerialName("review-start")
internal data class ReviewStart(override val head: String) : ReviewMark

@Serializable
@SerialName("review-reset")
internal data class ReviewReset(override val head: String?) : ReviewMark

internal enum class RoundKind { FIX, CONFLICT }

@Serializable
@SerialName("round")
internal data class Round(
    override val head: String,
    val of: RoundKind,
    val number: Int,
    val isForCommentsOnly: Boolean,
    val comments: List<CommentAnchor> = emptyList(),
) : StateRecord

@Serializable
@SerialName("resumes")
internal data class Resumes(override val head: String?, val count: Int) : StateRecord

@Serializable
@SerialName("attempt")
internal data class Attempt(override val head: String?, val number: Int, val isAskedForEdgeCases: Boolean) : StateRecord

@Serializable
internal data class ParkInputs(
    val base: String?,
    val label: Instant?,
    val comment: Instant?,
    val ready: Instant?,
    val approval: Instant?,
    val resolvedThreads: Int,
)

@Serializable
@SerialName("parked")
internal data class Parked(
    override val head: String?,
    val rule: String,
    val detail: String,
    val inputs: ParkInputs?,
    val blocker: String? = null,
) : StateRecord {
    val why: String get() = (if (detail.isBlank()) rule else "$rule: $detail").replace(gap, " ").trim()
}

internal enum class ParkInput { BASE, LABELS, COMMENTS, READY, APPROVAL, THREADS, BLOCKER }

@Serializable
@SerialName("unparked")
internal data class Unparked(
    override val head: String?,
    val input: ParkInput,
    val finished: List<String> = emptyList(),
) : StateRecord

@Serializable
@SerialName("hold")
internal data class Hold(override val head: String?, val isHeld: Boolean) : StateRecord

@Serializable
@SerialName("cleaned-up")
internal data class CleanedUp(override val head: String?) : StateRecord

internal sealed interface PullRequestMark : StateRecord

@Serializable
@SerialName("ready")
internal data class ReadyMark(override val head: String, val pullRequest: Int, val previous: Instant?) : PullRequestMark

internal enum class ReportStage { DONE, IN_REVIEW, READY_TO_MERGE }

@Serializable
@SerialName("reported")
internal data class Reported(override val head: String, val pullRequest: Int, val stage: ReportStage) : PullRequestMark

@Serializable
internal enum class EventType {
    @SerialName("ready")
    READY,

    @SerialName("merged")
    MERGED,

    @SerialName("parked")
    PARKED,

    @SerialName("stuck")
    STUCK,
    ;

    val label: String get() = name.lowercase()
}

@Serializable
internal data class EventBody(
    val id: String,
    val time: Long,
    val event: EventType,
    val ticket: String,
    val pr: String,
    val sha: String,
    val note: String,
)

@Serializable
@SerialName("event")
internal data class SentEvent(
    override val head: String?,
    val id: String,
    val isSent: Boolean,
    val body: EventBody? = null,
    val retryAt: Long? = null,
) : StateRecord {
    val isWaiting: Boolean get() = !isSent && body != null
}
