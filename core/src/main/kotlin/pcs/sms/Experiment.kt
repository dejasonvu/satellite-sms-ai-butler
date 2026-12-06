package pcs.sms

import java.io.File
import java.util.ArrayDeque
import kotlin.math.ceil

data class SmsTrace(
    val outgoing: Outgoing, val startedMs: Long,
    var completedSegments: Int = 0, var receivedMs: Long? = null,
)

data class FactScore(val fact: GoldFact, val arrivedMs: Long?) {
    val onTime: Boolean get() = arrivedMs != null && arrivedMs <= fact.deadlineSec * 1000
}

data class ExperimentResult(
    val scenarioId: String,
    val policy: Policy,
    val traces: List<SmsTrace>,
    val facts: List<FactScore>,
    val urgentDelaysMs: List<Long>,
    val goodReplies: Int,
    val plannedReplies: Int,
    val statuses: List<EventStatus>,
) {
    fun segments(direction: Direction) = traces.filter { it.outgoing.frame.type.direction == direction }
        .sumOf { it.completedSegments }
}

class Experiment(private val secondsPerSegment: Long = 30) {
    init { require(secondsPerSegment in 1..3600) }
    private val segmentMs = secondsPerSegment * 1000
    private data class Transfer(val trace: SmsTrace, var timeLeft: Long)

    fun run(scenario: Scenario, policy: Policy, model: ModelDecider): ExperimentResult {
        scenario.validate()
        val codec = SmsCodec(ByteArray(32) { it.toByte() }) // Internal simulation key only.
        val gateway = Gateway(GatewayState(), DeviceState(), codec, StandardSmsSegments, policy, model)
        val client = Client(DeviceState(), mutableListOf(), codec, StandardSmsSegments)
        val trace = mutableListOf<SmsTrace>()
        val replies = ArrayDeque<Outgoing>()
        val suspended = ArrayDeque<Transfer>()
        val onlineNotices = ArrayDeque<Outgoing>()
        val timelines = scenario.events.groupBy { it.firstAtMs }
        val scripts = scenario.replies.groupBy { it.atSec * 1000 }
        val digests = scenario.digestSlotsSec.map { it * 1000 }.toSet()
        val outages = scenario.blackouts.map { it.first() * 1000 }.toSet()
        val restores = scenario.blackouts.map { it.last() * 1000 }.toSet()
        val horizon = scenario.durationSec * 1000
        val times = sortedSetOf(horizon).apply {
            addAll(timelines.keys)
            addAll(scripts.keys)
            addAll(digests)
            addAll(outages)
            addAll(restores)
        }
        var now = 0L
        var available = true
        var active: Transfer? = null

        fun start(outgoing: Outgoing): Transfer {
            val item = SmsTrace(outgoing, now)
            trace += item
            return Transfer(item, segmentMs)
        }

        while (true) {
            val inFlight = active
            if (inFlight != null && inFlight.timeLeft == 0L) {
                val item = inFlight.trace
                item.completedSegments++
                if (item.completedSegments == item.outgoing.segments) {
                    val direction = item.outgoing.frame.type.direction
                    val frame = checkNotNull(codec.decode(item.outgoing.wire, direction))
                    val accepted = if (direction == Direction.DOWN) client.receive(frame) else gateway.receive(frame, now)
                    if (accepted) item.receivedMs = now
                    active = null
                } else {
                    inFlight.timeLeft = segmentMs
                }
            }
            if (now in outages) {
                available = false
                gateway.blackout()
                active?.let(suspended::addFirst)
                active = null
            }
            if (now in restores) {
                available = true
                if (policy != Policy.NONE) onlineNotices.addLast(client.hello())
            }
            timelines[now]?.sortedBy { it.id }?.forEach { gateway.ingest(it, now) }
            gateway.tick(now)
            if (now in digests) gateway.digestSlot(now)
            scripts[now]?.forEach { script ->
                val previous = trace.firstOrNull {
                    it.receivedMs != null && it.outgoing.frame.ref == "+" &&
                        it.outgoing.frame.type.direction == Direction.DOWN && script.eventId in it.outgoing.eventIds
                }
                if (previous != null) {
                    replies += client.reply(previous.outgoing.frame.id, script.body)
                }
            }
            if (now == horizon) break
            if (available && active == null) {
                active = when {
                    onlineNotices.isNotEmpty() -> start(onlineNotices.removeFirst())
                    suspended.isNotEmpty() -> suspended.removeFirst()
                    replies.isNotEmpty() -> start(replies.removeFirst())
                    else -> gateway.next(now)?.let(::start)
                }
            }
            val next = minOf(
                times.higher(now) ?: horizon,
                gateway.nextModelTime(now) ?: horizon,
                active?.let { now + it.timeLeft } ?: horizon,
            )
            active?.let { it.timeLeft -= next - now }
            now = next
        }

        val facts = scenario.gold.map { fact ->
            val delivered = trace.firstOrNull {
                it.receivedMs != null && fact.eventId in it.outgoing.eventIds && oneLine(fact.fact) in it.outgoing.frame.body
            }
            FactScore(fact, delivered?.receivedMs)
        }
        val origins = scenario.events.associateBy { it.id }
        val delays = facts.groupBy { it.fact.eventId }.mapNotNull { (eventId, scores) ->
            val delivered = scores.mapNotNull { it.arrivedMs }.minOrNull() ?: return@mapNotNull null
            delivered - origins.getValue(eventId).firstAtMs
        }
        val unmatched = gateway.state.replies.toMutableList()
        val successful = scenario.replies.count { script ->
            val index = unmatched.indexOfFirst {
                it.target.threadId == script.expectedThread && it.text == script.expectedText &&
                    (script.expectedChannel == null || it.target.channel == script.expectedChannel) &&
                    it.receivedAtMs in (script.atSec * 1000)..(script.deadlineSec * 1000)
            }
            if (index >= 0) unmatched.removeAt(index)
            index >= 0
        }
        return ExperimentResult(
            scenario.id, policy, trace, facts, delays, successful, scenario.replies.size,
            gateway.state.statuses.values.toList(),
        )
    }
}

private fun List<Long>.percentile(fraction: Double): String = if (isEmpty()) "" else
    sorted()[(ceil(size * fraction).toInt() - 1).coerceAtLeast(0)].toString()

private fun List<Long>.median(): Double? {
    if (isEmpty()) return null
    val ordered = sorted()
    return (ordered[(size - 1) / 2] + ordered[size / 2]) / 2.0
}

fun main(args: Array<String>) {
    require(args.size in 2..4) {
        "Usage: :core:run --args='SCENARIO.json OUTPUT_DIR [REPLAY.json|-] [SECONDS_PER_SEGMENT]'"
    }
    val scenario = ProjectJson.decodeFromString<Scenario>(File(args[0]).readText()).validate()
    val output = File(args[1]).also { it.mkdirs() }
    val replay = args.getOrNull(2)?.takeUnless { it == "-" }?.let {
        ProjectJson.decodeFromString<ReplayFile>(File(it).readText())
    }
    require(replay?.scenarioId == null || replay.scenarioId == scenario.id) { "Replay scenarioId does not match." }
    val experiment = Experiment(args.getOrNull(3)?.toLong() ?: 30)
    val model = replay?.let(::ReplayDecider) ?: ModelDecider { _, _ -> null }
    val policies = listOf(Policy.NONE, Policy.FORWARD_ALL, Policy.RULES, Policy.AI_HYBRID) +
        if (scenario.blackouts.isEmpty()) emptyList() else listOf(Policy.SMSC_FIFO, Policy.BUTLER_MERGE)
    val results = policies.map { experiment.run(scenario, it, model) }
    val baseline = results.first { it.policy == Policy.FORWARD_ALL }.segments(Direction.DOWN)

    fun csv(name: String, headings: String, rows: List<List<Any?>>) {
        File(output, name).bufferedWriter().use { writer ->
            writer.appendLine(headings)
            for (row in rows) writer.appendLine(row.joinToString(",") {
                "\"" + (it?.toString() ?: "").replace("\"", "\"\"") + "\""
            })
        }
    }

    csv("metrics.csv", "scenario,policy,replay_model,prompt_version,down_segments,up_segments,saved_vs_forward,on_time_facts,total_facts,on_time_rate,median_urgent_ms,p95_urgent_ms,correct_replies,planned_replies",
        results.map {
            val down = it.segments(Direction.DOWN)
            val onTime = it.facts.count(FactScore::onTime)
            listOf(
                it.scenarioId, it.policy, replay?.modelId, replay?.promptVersion, down, it.segments(Direction.UP),
                if (baseline == 0) null else 1.0 - down.toDouble() / baseline, onTime, it.facts.size,
                if (it.facts.isEmpty()) null else onTime.toDouble() / it.facts.size,
                it.urgentDelaysMs.median(), it.urgentDelaysMs.percentile(0.95), it.goodReplies, it.plannedReplies,
            )
        })
    csv("sms.csv", "scenario,policy,id,type,event_ids,body,completed_segments,total_segments,started_ms,received_ms",
        results.flatMap { result -> result.traces.map {
            listOf(result.scenarioId, result.policy, it.outgoing.frame.id, it.outgoing.frame.type,
                it.outgoing.eventIds.joinToString(" "), it.outgoing.frame.body, it.completedSegments, it.outgoing.segments,
                it.startedMs, it.receivedMs)
        } })
    csv("facts.csv", "scenario,policy,fact_id,event_id,expected,deadline_sec,received_ms,on_time_literal",
        results.flatMap { result -> result.facts.map {
            listOf(result.scenarioId, result.policy, it.fact.factId, it.fact.eventId, it.fact.fact, it.fact.deadlineSec,
                it.arrivedMs, it.onTime)
        } })
    csv("decisions.csv", "scenario,policy,event_id,category,reason", results.flatMap { result -> result.statuses.map {
        listOf(result.scenarioId, result.policy, it.id, it.category, it.reason)
    } })
    println(output.canonicalPath)
}
