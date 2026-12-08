package pcs.sms.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import pcs.sms.Frame
import pcs.sms.FrameType

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = (application as SmsApplication).store
        setContent { MaterialTheme { DeviceScreen(store) } }
    }

    @Composable
    private fun DeviceScreen(store: DeviceStore) {
        val revision = store.revision
        val saved = store.saved
        var settingsOpen by remember { mutableStateOf(saved.keyHex.isEmpty()) }
        var permissionsGranted by remember { mutableStateOf(store.hasPermissions()) }
        val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionsGranted = store.hasPermissions()
            store.tick()
        }
        val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()?.let(store::loadScenario)
            }
        }
        val openReplay = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()?.let(store::loadReplay)
            }
        }
        LaunchedEffect(store) {
            while (true) {
                permissionsGranted = store.hasPermissions()
                store.tick()
                delay(700)
            }
        }
        Scaffold { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Text(if (BuildConfig.IS_GATEWAY) "SMS 管家" else "SMS 受限端",
                        style = MaterialTheme.typography.headlineMedium)
                    Text("對方號碼 ${saved.destination}")
                    TextButton(onClick = { settingsOpen = !settingsOpen }) {
                        Text(if (settingsOpen) "收起配對設定" else "配對設定")
                    }
                    if (!permissionsGranted) Button(onClick = { grant.launch(store.permissions) }) { Text("授予簡訊權限") }
                    if (store.message.isNotBlank()) Text(store.message)
                    if (store.lastOrigin.isNotBlank()) Text("最近看到的簡訊來源 ${store.lastOrigin}")
                }
                if (settingsOpen) item { Pairing(saved, store) }
                if (saved.keyHex.isEmpty() || !permissionsGranted) return@LazyColumn
                if (BuildConfig.IS_GATEWAY) {
                    item {
                        Text(if (saved.gateway.reachable) "可達" else "不可達",
                            style = MaterialTheme.typography.titleLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                store.loadScenario(assets.open("demo.json").bufferedReader().use { it.readText() })
                            }) { Text("載入展示") }
                            TextButton(onClick = { open.launch(arrayOf("application/json", "text/plain")) }) { Text("匯入 JSON") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = store::digest) { Text("發送摘要") }
                            TextButton(onClick = store::blackout) { Text("模擬斷線") }
                        }
                        if (!saved.gateway.reachable) TextButton(onClick = {
                            store.loadScenario(assets.open("recovery.json").bufferedReader().use { it.readText() })
                        }) { Text("載入補送案例") }
                        FilterChip(
                            selected = saved.useReplay,
                            onClick = { store.useReplay(!saved.useReplay) },
                            label = { Text(if (saved.useReplay) "重播：${store.replayLabel ?: "等待相符情境"}" else "規則模式") },
                        )
                        TextButton(onClick = { openReplay.launch(arrayOf("application/json", "text/plain")) }) { Text("匯入重播檔") }
                        Text("待處理 ${saved.gateway.pending.size} 筆")
                    }
                    item { SectionTitle("模擬送件匣") }
                    items(saved.gateway.replies.asReversed().toList(), key = { "reply:${it.replyId}" }) {
                        LineCard("${it.target.channel} · ${it.target.source} · ${it.target.threadId}", it.text)
                    }
                    item { SectionTitle("分類紀錄") }
                    items(saved.gateway.statuses.values.map { it.copy() }.asReversed(), key = { "event:${it.id}" }) {
                        LineCard(it.id, "${it.category ?: "處理中"} · ${it.reason}")
                    }
                } else {
                    item {
                        Button(onClick = store::hello) { Text("恢復連線") }
                        SectionTitle("收件匣")
                    }
                    items(saved.inbox.asReversed().toList(), key = { "received:${it.id}" }) { frame ->
                        val sent = saved.sends.lastOrNull { it.frame.type == FrameType.R && it.frame.ref == frame.id }
                        // Pass plain values: PendingSms is mutated in place, so Compose would skip the card.
                        InboxCard(frame, sent?.frame?.body, sent?.status, store::reply)
                    }
                }
                item { SectionTitle("SMS 提交紀錄") }
                items(saved.sends.asReversed().take(20), key = { "sent:${it.frame.id}:$revision" }) { item ->
                    val state = when (item.status) {
                        SendStatus.WAITING -> "等待送出"
                        SendStatus.SENDING -> "提交中"
                        SendStatus.SUBMITTED -> "已提交給系統"
                        SendStatus.FAILED -> "失敗或結果不明"
                    }
                    LineCard("${item.frame.type} · ${item.frame.id} · ${item.segments} 段", state)
                    if (item.status == SendStatus.FAILED) TextButton(onClick = { store.retry(item.frame.id) }) {
                        Text("以原 ID 重送")
                    }
                }
            }
        }
    }
}

@Composable
private fun Pairing(saved: SavedDevice, store: DeviceStore) {
    var destination by remember(saved.destination) { mutableStateOf(saved.destination) }
    var sender by remember(saved.allowedSender) { mutableStateOf(saved.allowedSender) }
    var key by remember(saved.keyHex) { mutableStateOf(saved.keyHex) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(destination, { destination = it }, label = { Text("對方 AVD 埠號") }, singleLine = true)
        OutlinedTextField(sender, { sender = it }, label = { Text("允許的簡訊來源號碼") }, singleLine = true)
        OutlinedTextField(key, { key = it }, label = { Text("雙方相同的測試密鑰（64 位十六進位）") },
            visualTransformation = PasswordVisualTransformation(), singleLine = true)
        Button(onClick = { store.pair(destination, sender, key) }) { Text("儲存配對") }
    }
}

@Composable
private fun InboxCard(frame: Frame, replyBody: String?, replyStatus: SendStatus?, reply: (String, String) -> Unit) {
    var draft by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(when (frame.type) {
                FrameType.U -> "急件"
                FrameType.D -> "摘要"
                else -> "逐筆訊息"
            }, style = MaterialTheme.typography.titleMedium)
            Text(frame.body)
            if (frame.ref == "+" && replyBody != null) {
                // R body: A = 收到, C x = 收到並補充, T x = 只傳短句 (SPEC §4)
                val text = when {
                    replyBody == "A" -> "收到"
                    replyBody.startsWith("C ") -> "收到，" + replyBody.removePrefix("C ")
                    else -> replyBody.removePrefix("T ")
                }
                val state = when (replyStatus) {
                    SendStatus.SUBMITTED -> "已送出"
                    SendStatus.FAILED -> "送出失敗，可在下方以原 ID 重送"
                    else -> "送出中"
                }
                Text("✓ 已回覆：$text（$state）", color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleSmall)
            } else if (frame.ref == "+") {
                OutlinedTextField(draft, { draft = it }, label = { Text("短回覆") }, singleLine = true)
                TextButton(onClick = { reply(frame.id, "A") }) { Text("收到") }
                if (draft.isNotBlank()) {
                    TextButton(onClick = { reply(frame.id, "C ${draft.trim()}") }) { Text("收到並補充") }
                    TextButton(onClick = { reply(frame.id, "T ${draft.trim()}") }) { Text("只傳短句") }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    HorizontalDivider(Modifier.padding(top = 8.dp, bottom = 6.dp))
    Text(title, style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun LineCard(title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(body)
    }
}
