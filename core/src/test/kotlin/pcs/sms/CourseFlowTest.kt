package pcs.sms

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CourseFlowTest {
    private val codec = SmsCodec(ByteArray(32) { it.toByte() })

    @Test
    fun acceptsSignedTextWithEmbeddedEndAndRejectsEditsOrWrongDirection() {
        val frame = Frame(FrameType.U, "0001", "+", "診所：有 END 但內容還沒有結束。")
        val wire = codec.encode(frame)
        assertEquals(26 + frame.body.length, wire.length)
        assertEquals(frame, codec.decode(wire, Direction.DOWN))
        assertNull(codec.decode(wire.replace("沒有", "已經"), Direction.DOWN))
        assertNull(codec.decode(wire, Direction.UP))
        assertNull(codec.decode(" $wire", Direction.DOWN))
    }

    @Test
    fun countsUnicodeAndGsmEscapeLengthAtSegmentBoundaries() {
        val count = StandardSmsSegments
        assertEquals(1, count.count("語".repeat(70)))
        assertEquals(2, count.count("語".repeat(71)))
        assertEquals(3, count.count("🙂".repeat(67)))
        assertEquals(1, count.count("^".repeat(80)))
        assertEquals(2, count.count("^".repeat(81)))
        assertEquals(3, count.count("^".repeat(153)))
    }

    @Test
    fun routesOneReplyAndKeepsOverflowForTheNextDigest() {
        val gateway = gateway()
        gateway.ingest(event("urgent", "今天確認出席。", watched = true, replyable = true), 0)
        gateway.ingest(event("first", "甲".repeat(25)), 0)
        gateway.ingest(event("second", "乙".repeat(25)), 0)
        gateway.ingest(event("ad", "促銷", kind = EventKind.AD), 0)

        val urgent = assertNotNull(gateway.next(0))
        assertEquals(FrameType.U, urgent.frame.type)
        gateway.digestSlot(0)
        val digest = assertNotNull(gateway.next(0))
        assertEquals(listOf("first"), digest.eventIds)
        assertEquals(1, digest.segments)
        gateway.digestSlot(1000)
        assertEquals(listOf("second"), gateway.next(1000)?.eventIds)
        assertEquals(Category.DROP, gateway.state.statuses.getValue("ad").category)

        val client = Client(DeviceState(), mutableListOf(), codec, StandardSmsSegments)
        assertTrue(client.receive(urgent.frame))
        assertFalse(client.receive(urgent.frame))
        val reply = client.reply(urgent.frame.id, "C 確認出席")
        assertTrue(gateway.receive(reply.frame, 2000))
        assertFalse(gateway.receive(reply.frame, 3000))
        gateway.receive(Frame(FrameType.R, "0002", "9999", "A"), 4000)
        assertEquals("收到，確認出席。", gateway.state.replies.single().text)
        assertEquals(ReplyTarget("urgent", SourceType.CHAT, "來源"), gateway.state.replies.single().target)
    }

    @Test
    fun replacesQueuedAlertAndMergesShortUrgentMessagesAfterHello() {
        val gateway = gateway()
        gateway.blackout()
        gateway.ingest(event("v1", "東門關閉", EventKind.ALERT, revision = 1), 0)
        gateway.ingest(event("v2", "改走西門", EventKind.ALERT, revision = 2), 0)
        gateway.ingest(event("other", "需立即處理"), 0)
        assertNull(gateway.next(0))
        gateway.receive(Frame(FrameType.H, "0001", "-", "-"), 1000)
        val recovery = assertNotNull(gateway.next(1000))
        assertEquals(listOf("v2", "other"), recovery.eventIds)
        assertEquals(1, recovery.segments)
        assertFalse("東門關閉" in recovery.frame.body)
        assertEquals("-", recovery.frame.ref)
        assertNull(gateway.next(1000))
    }

    @Test
    fun protectsOneTimeCodesAndKeepsAlertsMovingWhenModelTimesOut() {
        val calls = mutableListOf<String>()
        val gateway = gateway(Policy.AI_HYBRID, ModelDecider { id, _ ->
            calls += id
            RecordedDecision(7000, ModelOutput(Category.DROP, ModelReason.CHAT, 0.99, 0))
        })
        gateway.ingest(event("otp", "不能保存", EventKind.OTP), 0)
        gateway.ingest(event("ordinary", "需要通知"), 0)
        gateway.ingest(event("alarm", "走樓梯", EventKind.ALERT, revision = 1), 0)
        assertEquals(listOf("ordinary"), calls)
        assertEquals(listOf("alarm"), gateway.next(0)?.eventIds)
        gateway.digestSlot(4000)
        assertNull(gateway.next(4000))
        gateway.digestSlot(5000)
        assertEquals(listOf("ordinary"), gateway.next(5000)?.eventIds)
        assertTrue("逾時" in gateway.state.statuses.getValue("ordinary").reason)
        assertFalse("不能保存" in ProjectJson.encodeToString(GatewayState.serializer(), gateway.state))
    }

    @Test
    fun virtualLinkCountsHelloAndCanCompareRawAndMergedRecovery() {
        val scenario = Scenario("test", listOf(
            event("v1", "東門關閉", EventKind.ALERT, revision = 1),
            event("v2", "改走西門", EventKind.ALERT, revision = 2),
            event("other", "需立即處理"),
        ), blackouts = listOf(listOf(0L, 40L)), gold = listOf(GoldFact("west", "v2", "改走西門", 105)), durationSec = 180)
        val runner = Experiment()
        val missing = ModelDecider { _, _ -> null }
        val merged = runner.run(scenario, Policy.BUTLER_MERGE, missing)
        val fifo = runner.run(scenario, Policy.SMSC_FIFO, missing)
        assertEquals(1, merged.segments(Direction.UP))
        assertEquals(1, fifo.segments(Direction.UP))
        assertTrue(merged.segments(Direction.DOWN) < fifo.segments(Direction.DOWN))
        assertTrue(merged.facts.single().onTime)
        assertFalse(fifo.facts.single().onTime)
    }

    private fun gateway(policy: Policy = Policy.RULES, model: ModelDecider = ModelDecider { _, _ -> null }) =
        Gateway(GatewayState(), DeviceState(), codec, StandardSmsSegments, policy, model)

    private fun event(
        id: String, text: String, kind: EventKind = EventKind.MESSAGE,
        watched: Boolean = false, replyable: Boolean = false, revision: Int = 0,
    ) = SourceEvent(id, 0, "來源", id, text, kind, 900, watched = watched, replyable = replyable,
        alertId = if (kind == EventKind.ALERT) "weather" else null, revision = revision)
}
