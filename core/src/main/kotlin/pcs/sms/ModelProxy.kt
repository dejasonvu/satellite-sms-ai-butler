package pcs.sms

import kotlinx.serialization.Serializable
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

@Serializable
data class ProxyReply(val output: ModelOutput, val modelId: String, val promptVersion: String = "", val elapsedMs: Long = 0)

/**
 * Calls tools/model_proxy.py (SPEC §3). Uses HttpURLConnection so it also runs on Android.
 * Never throws: every failure becomes a RecordedDecision with an error, which fromModel() turns
 * into the rule-based fallback.
 */
class ProxyModelDecider(
    private val baseUrl: String = "http://127.0.0.1:8787",
    private val readTimeoutMs: Int = MODEL_TIMEOUT_MS.toInt(),
) : ModelDecider {
    var modelId: String? = null
        private set
    var promptVersion: String? = null
        private set

    override fun decision(eventId: String, request: ModelRequest): RecordedDecision {
        val started = System.nanoTime()
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("$baseUrl/v1/decide").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 1000
                readTimeout = readTimeoutMs
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            connection.outputStream.use { it.write(ProjectJson.encodeToString(request).toByteArray()) }
            when (val code = connection.responseCode) {
                200 -> {
                    val reply = ProjectJson.decodeFromString<ProxyReply>(connection.inputStream.bufferedReader().readText())
                    modelId = reply.modelId
                    promptVersion = reply.promptVersion
                    RecordedDecision(elapsed(), reply.output)
                }
                400 -> RecordedDecision(elapsed(), error = "bad_request")
                502 -> RecordedDecision(elapsed(), error = "bad_output")
                504 -> RecordedDecision(elapsed(), error = "timeout")
                else -> RecordedDecision(elapsed(), error = "unavailable_$code")
            }
        } catch (_: SocketTimeoutException) {
            RecordedDecision(elapsed(), error = "timeout")
        } catch (_: Exception) {
            RecordedDecision(elapsed(), error = "unavailable")
        } finally {
            connection?.disconnect()
        }
    }
}

/**
 * Records live model decisions for one scenario (SPEC §3: one API call per event per prompt version).
 * Runs the scenario under AI_HYBRID so exactly the events that reach the model in the experiment are
 * sent, with the same sentences and fields.
 */
fun recordReplay(scenario: Scenario, model: ModelDecider, paceMs: Long, log: (String) -> Unit): Map<String, RecordedDecision> {
    val decisions = linkedMapOf<String, RecordedDecision>()
    val recorder = ModelDecider { eventId, request ->
        decisions.getOrPut(eventId) {
            if (decisions.isNotEmpty() && paceMs > 0) Thread.sleep(paceMs)
            (model.decision(eventId, request) ?: RecordedDecision(0, error = "unavailable")).also {
                log("$eventId ${it.output?.let { o -> "${o.category} ${o.reason} ${o.confidence}" } ?: it.error} ${it.elapsedMs}ms")
            }
        }
    }
    Experiment().run(scenario, Policy.AI_HYBRID, recorder)
    return decisions
}

fun main(args: Array<String>) {
    require(args.size in 2..4) {
        "Usage: :core:recordReplay --args='SCENARIO.json OUTPUT_REPLAY.json [PROXY_URL] [PACE_MS]'"
    }
    val scenario = ProjectJson.decodeFromString<Scenario>(File(args[0]).readText()).validate()
    val output = File(args[1])
    require(!output.exists()) { "${output.path} already exists. Delete it to re-record (one call per event per prompt version)." }
    val proxy = ProxyModelDecider(args.getOrElse(2) { "http://127.0.0.1:8787" })
    // Free-tier requests per minute are limited; space calls out (default 4.5 s ≈ 13 per minute).
    val decisions = recordReplay(scenario, proxy, args.getOrNull(3)?.toLong() ?: 4500, ::println)
    val modelId = proxy.modelId
    check(modelId != null) { "No call succeeded; is tools/model_proxy.py running? Nothing was written." }
    output.parentFile?.mkdirs()
    output.writeText(ProjectJson.encodeToString(ReplayFile(modelId, proxy.promptVersion ?: "", decisions, scenario.id)))
    val failed = decisions.count { it.value.output == null }
    println("${output.path}: ${decisions.size} decisions, $failed fell back to rules, model $modelId, prompt ${proxy.promptVersion}")
}
