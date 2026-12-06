package pcs.sms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val ProjectJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

enum class EventKind { MESSAGE, ALERT, AD, OTP }
enum class SourceType { CHAT, EMAIL, SMS, ALERT }
enum class Category { URGENT, DIGEST, DROP, EXPIRED }
enum class ModelReason { ACTION, INFO, CHAT, AD, MEDIA, DUPLICATE }
enum class Policy { NONE, FORWARD_ALL, RULES, AI_HYBRID, SMSC_FIFO, BUTLER_MERGE }

@Serializable
data class Attachment(val type: String, val count: Int = 1)

@Serializable
data class SourceEvent(
    val id: String,
    val atSec: Long,
    val source: String,
    val threadId: String,
    val text: String = "",
    val kind: EventKind = EventKind.MESSAGE,
    val expiresAtSec: Long,
    val channel: SourceType = SourceType.CHAT,
    val watched: Boolean = false,
    val muted: Boolean = false,
    val alwaysUrgent: Boolean = false,
    val replyable: Boolean = false,
    val privateMessage: Boolean = true,
    val alertId: String? = null,
    val revision: Int = 0,
    val attachments: List<Attachment> = emptyList(),
) {
    val sourceLabel: String get() = oneLine(source).replace('：', ' ').trim()
    val attachmentText: String get() = attachments.joinToString("、") { "${it.count} 個${oneLine(it.type)}" }
    val fullText: String get() = listOf(oneLine(text), attachmentText).filter(String::isNotEmpty).joinToString(" ")
    val firstAtMs: Long get() = atSec * 1000
    val expiresMs: Long get() = expiresAtSec * 1000

    fun sentences(): List<String> = Regex("[^。！？；\\r\\n]+[。！？；]*").findAll(text)
        .map { oneLine(it.value) }.filter(String::isNotEmpty).toList()
        .ifEmpty { listOf(fullText) }
}

@Serializable
data class GoldFact(val factId: String, val eventId: String, val fact: String, val deadlineSec: Long)

@Serializable
data class ReplyScript(
    val eventId: String, val atSec: Long, val body: String,
    val expectedThread: String, val expectedText: String, val deadlineSec: Long,
    val expectedChannel: SourceType? = null,
)

@Serializable
data class Scenario(
    val id: String,
    val events: List<SourceEvent>,
    val digestSlotsSec: List<Long> = emptyList(),
    val blackouts: List<List<Long>> = emptyList(),
    val gold: List<GoldFact> = emptyList(),
    val replies: List<ReplyScript> = emptyList(),
    val durationSec: Long,
) {
    fun validate(): Scenario {
        require(id.isNotBlank() && durationSec in 1..604800)
        val eventIds = events.map { it.id }.toSet()
        require(eventIds.size == events.size)
        require(events.all {
            it.id.isNotBlank() && it.threadId.isNotBlank() && it.sourceLabel.isNotBlank() &&
                it.atSec in 0..durationSec && it.expiresAtSec in it.atSec..604800 &&
                (it.kind == EventKind.OTP || it.fullText.isNotBlank() && it.fullText.length <= 1000) &&
                it.sourceLabel.length <= 60 &&
                (it.kind != EventKind.ALERT || !it.alertId.isNullOrBlank() && it.revision > 0) &&
                it.attachments.all { attachment -> attachment.type.isNotBlank() && attachment.count > 0 }
        })
        require(digestSlotsSec == digestSlotsSec.distinct().sorted() && digestSlotsSec.all { it in 0..durationSec })
        require(blackouts.all { it.size == 2 && it[0] in 0 until it[1] && it[1] <= durationSec })
        require(blackouts.zipWithNext().all { (first, next) -> first[1] < next[0] })
        require(gold.map { it.factId }.distinct().size == gold.size)
        require(gold.all { it.eventId in eventIds && it.fact.isNotBlank() && it.deadlineSec in 0..durationSec })
        require(replies.all { it.eventId in eventIds && it.atSec in 0..it.deadlineSec && it.deadlineSec <= durationSec })
        return this
    }
}

@Serializable
data class ModelRequest(
    val sentences: List<String>, val channel: SourceType, val atSec: Long,
    val watched: Boolean, val hasAttachment: Boolean,
)

@Serializable
data class ModelOutput(
    @SerialName("class") val category: Category,
    val reason: ModelReason,
    val confidence: Double,
    val sentence: Int,
)

@Serializable
data class RecordedDecision(val elapsedMs: Long, val output: ModelOutput? = null, val error: String? = null)

@Serializable
data class ReplayFile(
    val modelId: String, val promptVersion: String, val decisions: Map<String, RecordedDecision>,
    val scenarioId: String? = null,
)

fun interface ModelDecider {
    fun decision(eventId: String, request: ModelRequest): RecordedDecision?
}

class ReplayDecider(private val replay: ReplayFile) : ModelDecider {
    override fun decision(eventId: String, request: ModelRequest): RecordedDecision? = replay.decisions[eventId]
}

@Serializable
data class Classification(
    val category: Category,
    val reason: String,
    val summary: String = "",
)

internal const val MODEL_TIMEOUT_MS = 5000L

internal fun hardRule(event: SourceEvent, now: Long): Classification? = when {
    event.kind == EventKind.OTP -> Classification(Category.DROP, "驗證碼")
    event.expiresMs <= now -> Classification(Category.EXPIRED, "已過期")
    event.kind == EventKind.ALERT -> Classification(Category.URGENT, "官方警報")
    event.kind == EventKind.AD -> Classification(Category.DROP, "廣告")
    event.muted -> Classification(Category.DROP, "靜音對話")
    event.alwaysUrgent -> Classification(Category.URGENT, "一律急件")
    else -> null
}

internal fun rules(event: SourceEvent): Classification {
    val timeWords = listOf("今天", "今晚", "之前")
    val actionWords = listOf("確認", "回覆", "改期", "取消")
    if (event.watched && timeWords.any(event.text::contains) && actionWords.any(event.text::contains) ||
        event.privateMessage && listOf("需立即", "立刻處理").any(event.text::contains)
    ) return Classification(Category.URGENT, "關鍵字規則")
    return Classification(Category.DIGEST, "一般訊息", event.sentences().first())
}

internal fun fromModel(
    event: SourceEvent, baseline: Classification, record: RecordedDecision?,
): Classification {
    fun fallback(reason: String) = baseline.copy(reason = "${baseline.reason} · 模型${reason}")
    if (record == null) return fallback("無重播")
    if (record.elapsedMs > MODEL_TIMEOUT_MS) return fallback("逾時")
    if (record.error != null) return fallback("不可用或格式錯誤")
    val output = record.output ?: return fallback("不可用或格式錯誤")
    val sentences = event.sentences()
    if (record.elapsedMs < 0 || output.category == Category.EXPIRED ||
        output.confidence !in 0.0..1.0 || output.sentence !in sentences.indices
    ) return fallback("格式錯誤")
    if (output.confidence < 0.75) return fallback("信心不足")

    val reason = "模型 ${output.reason}"
    return when (output.category) {
        Category.URGENT -> Classification(Category.URGENT, reason)
        Category.DROP -> if (output.reason in setOf(ModelReason.CHAT, ModelReason.AD, ModelReason.MEDIA)) {
            Classification(Category.DROP, reason)
        } else fallback("捨棄理由不符")
        else -> Classification(Category.DIGEST, reason, sentences[output.sentence])
    }
}
