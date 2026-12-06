package pcs.sms

import kotlinx.serialization.Serializable

@Serializable
data class EventStatus(val id: String, var category: Category?, var reason: String)

@Serializable
data class PendingEvent(
    val event: SourceEvent,
    var decision: Classification,
    val readyAtMs: Long,
)

@Serializable
data class DigestBatch(val body: String, val items: List<PendingEvent>, val expiresMs: Long)

@Serializable
data class ReplyTarget(val threadId: String, val channel: SourceType, val source: String)

@Serializable
data class ChannelReply(val replyId: String, val target: ReplyTarget, val text: String, val receivedAtMs: Long)

@Serializable
data class GatewayState(
    var reachable: Boolean = true,
    var justRecovered: Boolean = false,
    val pending: MutableList<PendingEvent> = mutableListOf(),
    val latestAlertRevision: MutableMap<String, Int> = linkedMapOf(),
    val statuses: MutableMap<String, EventStatus> = linkedMapOf(),
    val replyThreads: MutableMap<String, ReplyTarget> = linkedMapOf(),
    val replies: MutableList<ChannelReply> = mutableListOf(),
    var digest: DigestBatch? = null,
)

data class Outgoing(val frame: Frame, val wire: String, val segments: Int, val eventIds: List<String> = emptyList())

class Gateway(
    val state: GatewayState,
    private val device: DeviceState,
    private val codec: SmsCodec,
    private val segmenter: SmsSegmenter,
    private val policy: Policy,
    private val model: ModelDecider = ModelDecider { _, _ -> null },
) {
    private val fifo = policy == Policy.SMSC_FIFO || policy == Policy.FORWARD_ALL
    private val chronological = compareBy<PendingEvent>({ it.event.atSec }, { it.event.id })
    private val priority = compareBy<PendingEvent> { it.event.kind != EventKind.ALERT }.then(chronological)

    fun ingest(event: SourceEvent, now: Long, relativeAtSec: Long = event.atSec) {
        if (event.id in state.statuses) return
        if (policy == Policy.NONE) return
        val hard = hardRule(event, now)
        val baseline = when {
            hard?.category == Category.EXPIRED || event.kind == EventKind.OTP -> checkNotNull(hard)
            policy == Policy.FORWARD_ALL -> Classification(Category.URGENT, "逐筆轉發")
            else -> hard ?: rules(event)
        }
        if (baseline.category == Category.URGENT && event.kind == EventKind.ALERT && !fifo) {
            val alertId = checkNotNull(event.alertId)
            if (event.revision <= (state.latestAlertRevision[alertId] ?: 0)) {
                state.statuses[event.id] = EventStatus(event.id, Category.DROP, "舊版警報")
                return
            }
            state.latestAlertRevision[alertId] = event.revision
            val previous = state.pending.filter { it.event.kind == EventKind.ALERT && it.event.alertId == alertId }
            previous.forEach { state.statuses[it.event.id] = EventStatus(it.event.id, Category.DROP, "被新版警報取代") }
            state.pending.removeAll(previous.toSet())
        }

        val useModel = hard == null && baseline.category == Category.DIGEST &&
            policy in setOf(Policy.AI_HYBRID, Policy.BUTLER_MERGE, Policy.SMSC_FIFO)
        val record = if (useModel) {
            try {
                model.decision(event.id, ModelRequest(
                    event.sentences(), event.channel, relativeAtSec, event.watched, event.attachments.isNotEmpty(),
                ))
            } catch (_: Exception) {
                RecordedDecision(elapsedMs = 0, error = "unavailable")
            }
        } else null
        val delay = record?.elapsedMs?.coerceIn(0, MODEL_TIMEOUT_MS) ?: 0
        val decision = if (useModel) fromModel(event, baseline, record) else baseline
        state.statuses[event.id] = if (delay == 0L) EventStatus(event.id, decision.category, decision.reason)
        else EventStatus(event.id, null, "等待模型")
        if (delay > 0 || decision.category in setOf(Category.URGENT, Category.DIGEST)) {
            state.pending += PendingEvent(event, decision, now + delay)
        }
    }

    fun nextModelTime(now: Long): Long? = state.pending.map { it.readyAtMs }.filter { it > now }.minOrNull()

    fun tick(now: Long) {
        val iterator = state.pending.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val status = state.statuses.getValue(item.event.id)
            if (item.event.expiresMs <= now) {
                status.category = Category.EXPIRED
                status.reason = "已過期"
                iterator.remove()
            } else if (item.readyAtMs <= now) {
                status.category = item.decision.category
                status.reason = item.decision.reason
                if (item.decision.category == Category.DROP) iterator.remove()
            }
        }
        state.digest?.let { batch ->
            if (batch.expiresMs <= now) {
                for (item in batch.items) {
                    if (item.event.expiresMs <= now) {
                        val id = item.event.id
                        state.statuses[id] = EventStatus(id, Category.EXPIRED, "摘要待傳時過期")
                    } else {
                        state.pending += item
                    }
                }
                state.digest = null
            }
        }
    }

    fun blackout() {
        state.reachable = false
        state.justRecovered = false
    }

    fun receive(frame: Frame, now: Long): Boolean {
        if (frame.type.direction != Direction.UP || !device.received.add(frame.id)) return false
        if (frame.type == FrameType.H) {
            if (!state.reachable) state.justRecovered = !fifo
            state.reachable = true
        } else {
            val target = state.replyThreads[frame.ref] ?: return true
            val text = when {
                frame.body == "A" -> "收到。"
                frame.body.startsWith("C ") -> "收到，" + frame.body.drop(2).let {
                    if (it.last() in "。！？.!?") it else "$it。"
                }
                else -> frame.body.drop(2)
            }
            state.replies += ChannelReply(frame.id, target, text, now)
        }
        return true
    }

    fun digestSlot(now: Long) {
        tick(now)
        if (!state.reachable || state.digest != null || policy in setOf(Policy.NONE, Policy.FORWARD_ALL)) return
        val candidates = state.pending.filter { it.readyAtMs <= now && it.decision.category == Category.DIGEST }
            .sortedWith(chronological)
        val selected = mutableListOf<PendingEvent>()
        for (item in candidates) {
            val body = digestBody(selected + item)
            if (parts(FrameType.D, "-", body) == 1) selected += item
        }
        if (selected.isEmpty()) return
        state.digest = DigestBatch(digestBody(selected), selected, selected.minOf { it.event.expiresMs })
        state.pending.removeAll(selected.toSet())
    }

    fun next(now: Long): Outgoing? {
        tick(now)
        if (!state.reachable || policy == Policy.NONE) return null
        val urgent = state.pending.filter { it.readyAtMs <= now && it.decision.category == Category.URGENT }
            .sortedWith(if (fifo) chronological else priority)
        if (urgent.isNotEmpty()) {
            val first = urgent.first()
            val type = if (policy == Policy.FORWARD_ALL) FrameType.F else FrameType.U
            val selected = if (state.justRecovered && !first.event.replyable) mergeUrgent(urgent) else listOf(first)
            val single = selected.singleOrNull()?.event
            val ref = if (single?.replyable == true) "+" else "-"
            val outgoing = outgoing(type, ref, urgentBody(selected), selected.map { it.event.id })
            if (ref == "+" && single != null) {
                state.replyThreads[outgoing.frame.id] = ReplyTarget(single.threadId, single.channel, single.sourceLabel)
            }
            state.pending.removeAll(selected.toSet())
            return outgoing
        }
        state.justRecovered = false
        val digest = state.digest ?: return null
        val outgoing = outgoing(FrameType.D, "-", digest.body, digest.items.map { it.event.id })
        state.digest = null
        return outgoing
    }

    private fun mergeUrgent(urgent: List<PendingEvent>): List<PendingEvent> {
        val selected = mutableListOf(urgent.first())
        for (item in urgent.drop(1)) {
            if (item.event.replyable) break
            val merged = urgentBody(selected + item)
            if (merged.length > 8100) break
            val separate = parts(FrameType.U, "-", urgentBody(selected)) + parts(FrameType.U, "-", urgentBody(listOf(item)))
            if (parts(FrameType.U, "-", merged) >= separate) break
            selected += item
        }
        return selected
    }

    private fun urgentBody(items: List<PendingEvent>) =
        items.joinToString("｜") { "${it.event.sourceLabel}：${it.event.fullText}" }

    private fun digestBody(items: List<PendingEvent>) =
        items.groupBy { it.event.channel to it.event.threadId }.values.joinToString("｜") { thread ->
            "${thread.first().event.sourceLabel} ${thread.size} 則：" +
                thread.joinToString(" ") { it.decision.summary }
        }

    private fun parts(type: FrameType, ref: String, body: String) =
        segmenter.count(codec.encode(Frame(type, device.id(), ref, body)))

    private fun outgoing(type: FrameType, ref: String, body: String, ids: List<String>): Outgoing {
        val frame = Frame(type, device.allocate(), ref, body)
        val wire = codec.encode(frame)
        return Outgoing(frame, wire, segmenter.count(wire), ids)
    }
}

class Client(
    private val state: DeviceState,
    val inbox: MutableList<Frame>,
    private val codec: SmsCodec,
    private val segmenter: SmsSegmenter,
) {
    fun receive(frame: Frame): Boolean {
        if (frame.type.direction != Direction.DOWN || !state.received.add(frame.id)) return false
        inbox += frame
        return true
    }

    fun hello(): Outgoing = uplink(FrameType.H, "-", "-")

    fun reply(ref: String, command: String): Outgoing {
        require(inbox.any { it.id == ref && it.ref == "+" && it.type in setOf(FrameType.U, FrameType.F) }) {
            "這則訊息無法回覆。"
        }
        return uplink(FrameType.R, ref, oneLine(command))
    }

    private fun uplink(type: FrameType, ref: String, body: String): Outgoing {
        val frame = Frame(type, state.id(), ref, body)
        val wire = codec.encode(frame)
        val count = segmenter.count(wire)
        require(count == 1) { "短回覆超過一段 SMS，請縮短內容。" }
        state.allocate()
        return Outgoing(frame, wire, count)
    }
}
