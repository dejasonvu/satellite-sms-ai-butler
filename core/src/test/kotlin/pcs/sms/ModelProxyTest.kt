package pcs.sms

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelProxyTest {
    private val servers = mutableListOf<HttpServer>()
    private val request = ModelRequest(listOf("週三聚餐改到19:00。"), SourceType.CHAT, 60, watched = false, hasAttachment = false)

    @AfterTest
    fun stop() = servers.forEach { it.stop(0) }

    /** A stand-in for tools/model_proxy.py that answers every request with [status] and [body]. */
    private fun proxy(status: Int, body: String, delayMs: Long = 0, seen: MutableList<String>? = null): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/decide") { exchange ->
            seen?.add(exchange.requestBody.bufferedReader().readText())
            Thread.sleep(delayMs)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    @Test
    fun parsesAValidReplyAndRemembersModelAndPrompt() {
        val seen = mutableListOf<String>()
        val decider = ProxyModelDecider(proxy(200,
            """{"output":{"class":"DROP","reason":"CHAT","confidence":0.8,"sentence":0},"modelId":"m1","promptVersion":"v1","elapsedMs":5}""",
            seen = seen))
        val record = decider.decision("e1", request)
        assertEquals(ModelOutput(Category.DROP, ModelReason.CHAT, 0.8, 0), record.output)
        assertNull(record.error)
        assertEquals("m1", decider.modelId)
        assertEquals("v1", decider.promptVersion)
        assertEquals(request, ProjectJson.decodeFromString<ModelRequest>(seen.single()))
    }

    @Test
    fun proxyErrorsBecomeRecordedErrors() {
        for ((status, error) in listOf(400 to "bad_request", 502 to "bad_output", 503 to "unavailable_503", 504 to "timeout")) {
            val record = ProxyModelDecider(proxy(status, """{"error":"x"}""")).decision("e1", request)
            assertNull(record.output)
            assertEquals(error, record.error)
        }
    }

    @Test
    fun slowOrMissingProxyFallsBackWithoutThrowing() {
        val slow = ProxyModelDecider(proxy(200, "{}", delayMs = 800), readTimeoutMs = 200).decision("e1", request)
        assertEquals("timeout", slow.error)
        val port = java.net.ServerSocket(0).use { it.localPort }  // closed again, so connections are refused
        assertEquals("unavailable", ProxyModelDecider("http://127.0.0.1:$port").decision("e1", request).error)
    }

    @Test
    fun recorderCallsTheModelOncePerEligibleEventOnly() {
        val scenario = ProjectJson.decodeFromString<Scenario>(File("../fixtures/demo.json").readText()).validate()
        val calls = mutableListOf<String>()
        val decisions = recordReplay(scenario, { id, _ ->
            calls += id
            RecordedDecision(100, ModelOutput(Category.DIGEST, ModelReason.INFO, 0.9, 0))
        }, paceMs = 0) {}
        assertEquals(calls, calls.distinct())
        assertEquals(calls.toSet(), decisions.keys)
        assertTrue(calls.isNotEmpty())
        // Alerts, ads and one-time codes are decided by hard rules and must never reach the model.
        val hardRuled = scenario.events.filter { it.kind != EventKind.MESSAGE }.map { it.id }
        assertTrue(hardRuled.isNotEmpty() && hardRuled.none(calls::contains))
        assertNotNull(decisions.values.first().output)
    }
}
