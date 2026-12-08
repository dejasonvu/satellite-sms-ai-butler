package pcs.sms.app

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.Serializable
import pcs.sms.*

enum class SendStatus { WAITING, SENDING, SUBMITTED, FAILED }

@Serializable
data class PendingSms(
    val frame: Frame, val wire: String, val segments: Int,
    var status: SendStatus = SendStatus.WAITING,
    var attempt: Int = 0, var startedAtMs: Long = 0,
    val successes: MutableSet<Int> = mutableSetOf(),
    val failures: MutableSet<Int> = mutableSetOf(),
)

@Serializable
data class SavedDevice(
    var destination: String = if (BuildConfig.IS_GATEWAY) "5554" else "5556",
    var allowedSender: String = if (BuildConfig.IS_GATEWAY) "15555215554" else "15555215556",
    var keyHex: String = "",
    val device: DeviceState = DeviceState(),
    val gateway: GatewayState = GatewayState(),
    val inbox: MutableList<Frame> = mutableListOf(),
    val sends: MutableList<PendingSms> = mutableListOf(),
    var scenarioId: String? = null,
    var epochSeconds: Long = 0,
    var toImport: List<SourceEvent> = emptyList(),
    var useReplay: Boolean = false,
    var importedReplay: ReplayFile? = null,
    var lastDigestSlot: String? = null,
)

class SmsApplication : Application() {
    val store by lazy { DeviceStore(this) }
}

class DeviceStore(private val context: Context) {
    private val file = AtomicFile(context.filesDir.resolve("device.json"))
    // Built-in replays from fixtures/replay, matched by scenarioId. Recorded Gemini files win over the mock.
    private val builtInReplays: List<ReplayFile> = (context.assets.list("replay") ?: emptyArray())
        .sortedBy { if ("gemini" in it) 0 else 1 }
        .mapNotNull { name ->
            runCatching {
                context.assets.open("replay/$name").bufferedReader().use { ProjectJson.decodeFromString<ReplayFile>(it.readText()) }
            }.getOrNull()
        }
    var message by androidx.compose.runtime.mutableStateOf("")
        private set
    var lastOrigin by androidx.compose.runtime.mutableStateOf("")
        private set
    var revision by mutableIntStateOf(0)
        private set
    var saved: SavedDevice = try {
        ProjectJson.decodeFromString<SavedDevice>(file.readFully().decodeToString())
    } catch (_: java.io.FileNotFoundException) {
        SavedDevice()
    } catch (_: Exception) {
        message = "無法讀取裝置資料，請使用新密鑰重新配對。"
        SavedDevice()
    }
        private set

    private val sms = checkNotNull(context.getSystemService(SmsManager::class.java))
    private val segmenter = SmsSegmenter { sms.divideMessage(it).size }
    val permissions = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE)
    fun hasPermissions() = permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun codec(): SmsCodec? = SmsCodec.parseKey(saved.keyHex)?.let(::SmsCodec)
    private fun gateway(codec: SmsCodec): Gateway {
        val replay = availableReplay
        val useReplay = saved.useReplay && replay != null
        val model: ModelDecider = if (useReplay) ReplayDecider(checkNotNull(replay)) else ModelDecider { _, _ -> null }
        return Gateway(saved.gateway, saved.device, codec, segmenter,
            if (useReplay) Policy.AI_HYBRID else Policy.RULES, model)
    }
    private val availableReplay: ReplayFile?
        get() = saved.importedReplay?.takeIf { it.scenarioId == saved.scenarioId }
            ?: builtInReplays.firstOrNull { saved.scenarioId != null && it.scenarioId == saved.scenarioId }
    val replayLabel: String?
        get() = availableReplay?.modelId
    private fun client(codec: SmsCodec) = Client(saved.device, saved.inbox, codec, segmenter)

    fun pair(destination: String, sender: String, key: String) = action {
        require(destination.matches(Regex("[+]?[0-9]{4,16}")) && number(sender).matches(Regex("[0-9]{4,16}"))) {
            "請輸入有效的對方號碼。"
        }
        val normalized = key.trim().lowercase()
        require(SmsCodec.parseKey(normalized) != null) { "密鑰須為 64 個十六進位字元。" }
        if (saved.keyHex != normalized) saved = SavedDevice(keyHex = normalized)
        saved.destination = destination
        saved.allowedSender = number(sender)
        message = "配對設定已儲存。"
        commit()
    }

    fun loadScenario(json: String) = action {
        require(BuildConfig.IS_GATEWAY)
        requirePaired()
        val scenario = ProjectJson.decodeFromString<Scenario>(json).validate()
        require(scenario.events.none { it.id in saved.gateway.statuses }) {
            "這個案例已載入。重跑展示可用新密鑰重新配對，或選擇不同的案例。"
        }
        require(saved.toImport.isEmpty()) { "目前仍有情境事件等待匯入。" }
        saved.scenarioId = scenario.id
        saved.epochSeconds = System.currentTimeMillis() / 1000
        saved.toImport = scenario.events.map {
            if (it.kind == EventKind.OTP) it.copy(text = "", attachments = emptyList()) else it
        }.sortedWith(compareBy(SourceEvent::atSec, SourceEvent::id))
        message = "已載入 ${scenario.id}。"
        commit()
        tick()
    }

    fun useReplay(enabled: Boolean) {
        saved.useReplay = enabled
        commit()
    }

    fun loadReplay(json: String) = action {
        requirePaired()
        val replay = ProjectJson.decodeFromString<ReplayFile>(json)
        require(!replay.scenarioId.isNullOrBlank() && replay.modelId.isNotBlank() && replay.promptVersion.isNotBlank()) {
            "重播檔須提供 scenarioId、modelId 與 promptVersion。"
        }
        saved.importedReplay = replay
        saved.useReplay = true
        message = "已載入 ${replay.scenarioId} 的模型重播。"
        commit()
    }

    fun blackout() = action {
        gateway(requirePaired()).blackout()
        message = "模擬斷線中，等待 Client 傳 H。"
        commit()
    }

    fun digest() = action {
        val engine = gateway(requirePaired())
        engine.digestSlot(System.currentTimeMillis())
        commit()
        drain()
    }

    fun hello() = action { enqueue(client(requirePaired()).hello()); drain() }
    fun reply(ref: String, command: String) = action { enqueue(client(requirePaired()).reply(ref, command)); drain() }

    fun onSms(origin: String, wire: String) {
        lastOrigin = origin
        val codec = codec() ?: return
        if (number(origin) != saved.allowedSender) return
        val direction = if (BuildConfig.IS_GATEWAY) Direction.UP else Direction.DOWN
        val frame = codec.decode(wire, direction) ?: return
        if (frame.type in setOf(FrameType.R, FrameType.H, FrameType.D) && segmenter.count(wire) != 1) return
        val accepted = if (BuildConfig.IS_GATEWAY) gateway(codec).receive(frame, System.currentTimeMillis())
        else client(codec).receive(frame)
        if (accepted) {
            commit()
            drain()
        }
    }

    fun tick() = action {
        val now = System.currentTimeMillis()
        if (BuildConfig.IS_GATEWAY) codec()?.let { key ->
            val engine = gateway(key)
            val due = saved.toImport.takeWhile { (saved.epochSeconds + it.atSec) * 1000 <= now }
            if (due.isNotEmpty()) {
                for (event in due) {
                    engine.ingest(event.copy(
                        atSec = saved.epochSeconds + event.atSec,
                        expiresAtSec = saved.epochSeconds + event.expiresAtSec,
                    ), now, event.atSec)
                }
                saved.toImport = saved.toImport.drop(due.size)
                commit()
            }
            val slot = mostRecentSlot(now)
            if (slot != saved.lastDigestSlot) {
                if (saved.lastDigestSlot != null) engine.digestSlot(now)
                saved.lastDigestSlot = slot
                commit()
            }
            // Publish state changes even when an offline model result only changes a classification.
            val before = saved.gateway.statuses.values.map { it.category to it.reason }
            engine.tick(now)
            if (before != saved.gateway.statuses.values.map { it.category to it.reason }) commit()
        }
        val timedOut = saved.sends.filter { it.status == SendStatus.SENDING && now - it.startedAtMs >= 30000 }
        if (timedOut.isNotEmpty()) {
            timedOut.forEach { it.status = SendStatus.FAILED }
            message = "未收到 SMS 提交結果，可手動用原封包重送。"
            commit()
        }
        drain()
    }

    fun retry(id: String) = action {
        val item = saved.sends.firstOrNull { it.frame.id == id && it.status == SendStatus.FAILED } ?: return@action
        item.status = SendStatus.WAITING
        commit()
        drain()
    }

    fun onSendResult(id: String, attempt: Int, part: Int, ok: Boolean) {
        val item = saved.sends.find { it.frame.id == id } ?: return
        if (item.attempt != attempt || item.status != SendStatus.SENDING || part !in 0 until item.segments) return
        if (ok) item.successes.add(part) else item.failures.add(part)
        if ((item.successes + item.failures).size == item.segments) {
            item.status = if (item.failures.isEmpty()) SendStatus.SUBMITTED else SendStatus.FAILED
            if (item.status == SendStatus.FAILED) message = "SMS 提交失敗，可用同一個 ID 手動重送。"
        }
        commit()
        drain()
    }

    private fun drain() {
        if (!hasPermissions() || saved.sends.any { it.status == SendStatus.SENDING }) return
        val codec = codec() ?: return
        if (BuildConfig.IS_GATEWAY && !saved.gateway.reachable) return
        val item = saved.sends.firstOrNull { it.status == SendStatus.WAITING && it.frame.type == FrameType.H }
            ?: saved.sends.firstOrNull { it.status == SendStatus.WAITING }
            ?: if (BuildConfig.IS_GATEWAY) gateway(codec).next(System.currentTimeMillis())?.let {
                PendingSms(it.frame, it.wire, it.segments).also(saved.sends::add)
            } else null
        if (item == null) return
        item.status = SendStatus.SENDING
        item.startedAtMs = System.currentTimeMillis()
        item.attempt++
        item.successes.clear()
        item.failures.clear()
        commit()
        try {
            val parts = sms.divideMessage(item.wire)
            check(parts.size == item.segments)
            val intents = ArrayList(parts.indices.map { part ->
                val result = Intent(context, SendResultReceiver::class.java).apply {
                    data = Uri.parse("pcssms://sent/${item.frame.id}/${item.attempt}/$part")
                }
                PendingIntent.getBroadcast(context, 0, result, PendingIntent.FLAG_IMMUTABLE)
            })
            if (parts.size == 1) sms.sendTextMessage(saved.destination, null, parts.single(), intents.single(), null)
            else sms.sendMultipartTextMessage(saved.destination, null, parts, intents, null)
        } catch (_: Exception) {
            item.status = SendStatus.FAILED
            message = "SMS 無法提交，請確認權限、號碼與模擬器服務。"
            commit()
        }
    }

    private fun enqueue(outgoing: Outgoing) {
        saved.sends += PendingSms(outgoing.frame, outgoing.wire, outgoing.segments)
        commit()
    }

    private fun requirePaired(): SmsCodec = requireNotNull(codec()) { "請先完成配對。" }

    private fun action(block: () -> Unit) {
        try {
            block()
        } catch (error: IllegalArgumentException) {
            message = error.message?.takeUnless { it.contains("JSON input") } ?: "請檢查輸入資料。"
        } catch (_: IllegalStateException) {
            message = "目前無法執行這個操作，請檢查設定。"
        }
    }

    private fun commit() {
        val stream = file.startWrite()
        try {
            stream.write(ProjectJson.encodeToString(SavedDevice.serializer(), saved).encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        revision++
    }

    private fun mostRecentSlot(now: Long): String {
        val taipei = Instant.ofEpochMilli(now).atZone(ZoneId.of("Asia/Taipei"))
        val time = taipei.toLocalTime()
        return when {
            time >= LocalTime.of(18, 0) -> "${taipei.toLocalDate()}T18:00"
            time >= LocalTime.of(9, 0) -> "${taipei.toLocalDate()}T09:00"
            else -> "${taipei.toLocalDate().minusDays(1)}T18:00"
        }
    }

    private fun number(text: String) = text.filter { it in '0'..'9' }
}

class IncomingSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        val origin = messages.firstOrNull()?.originatingAddress ?: return
        if (messages.any { it.originatingAddress != origin || it.messageBody == null }) return
        (context.applicationContext as SmsApplication).store.onSms(origin, messages.joinToString("") { it.messageBody })
    }
}

class SendResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val path = intent.data?.pathSegments ?: return
        if (path.size != 3) return
        val attempt = path[1].toIntOrNull() ?: return
        val part = path[2].toIntOrNull() ?: return
        (context.applicationContext as SmsApplication).store.onSendResult(path[0], attempt, part, resultCode == Activity.RESULT_OK)
    }
}
