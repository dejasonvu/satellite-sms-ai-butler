package pcs.sms

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable

enum class Direction(val label: String) { DOWN("G>C"), UP("C>G") }

enum class FrameType(val direction: Direction) {
    U(Direction.DOWN), D(Direction.DOWN), F(Direction.DOWN), R(Direction.UP), H(Direction.UP)
}

@Serializable
data class Frame(val type: FrameType, val id: String, val ref: String, val body: String)

class SmsCodec(key: ByteArray) {
    init { require(key.size == 32) }
    private val key = SecretKeySpec(key.copyOf(), "HmacSHA256")

    fun encode(frame: Frame): String {
        require(valid(frame))
        return "${header(frame)} ${tag(frame)} ${frame.body} END"
    }

    fun decode(wire: String, expected: Direction): Frame? {
        if (wire.length > 8192) return null
        val match = wirePattern.matchEntire(wire) ?: return null
        val (type, id, ref, signature, body) = match.destructured
        val frame = Frame(FrameType.valueOf(type), id, ref, body)
        if (frame.type.direction != expected || !valid(frame)) return null
        return frame.takeIf {
            MessageDigest.isEqual(signature.toByteArray(Charsets.US_ASCII), tag(it).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun header(frame: Frame) = "BEGIN ${frame.type} ${frame.id} ${frame.ref}"
    private fun tag(frame: Frame): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        val text = "${frame.type.direction.label} ${header(frame)} ${frame.body} END"
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(text.toByteArray(Charsets.UTF_8))).take(6)
    }

    private fun valid(frame: Frame): Boolean {
        if (!validId(frame.id) || frame.body.isBlank() || frame.body.length > 8100 ||
            frame.body != frame.body.trim() || frame.body.any(Char::isISOControl) ||
            !Charsets.UTF_8.newEncoder().canEncode(frame.body)
        ) return false
        return when (frame.type) {
            FrameType.U, FrameType.F -> frame.ref in setOf("+", "-") &&
                frame.body.substringBefore('：').isNotBlank() && frame.body.substringAfter('：', "").isNotBlank()
            FrameType.D -> frame.ref == "-"
            FrameType.H -> frame.ref == "-" && frame.body == "-"
            FrameType.R -> validId(frame.ref) && (frame.body == "A" ||
                (frame.body.startsWith("C ") || frame.body.startsWith("T ")) &&
                frame.body.drop(2).isNotBlank() && frame.body.drop(2) == frame.body.drop(2).trim())
        }
    }

    companion object {
        private val wirePattern = Regex("""BEGIN ([UDFRH]) ([0-9A-Z]{4}) ([+\-]|[0-9A-Z]{4}) ([A-Za-z0-9_-]{6}) (.+) END""")
        private val idPattern = Regex("[0-9A-Z]{4}")
        private fun validId(id: String) = id != "0000" && idPattern.matches(id)

        fun parseKey(hex: String): ByteArray? {
            if (hex.length != 64 || hex.any { it !in "0123456789abcdefABCDEF" }) return null
            return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }
}

@Serializable
data class DeviceState(var nextId: Int = 1, val received: MutableSet<String> = linkedSetOf()) {
    fun id(): String {
        check(nextId in 1 until 36 * 36 * 36 * 36) { "序號已用完，請以新密鑰配對。" }
        return nextId.toString(36).uppercase().padStart(4, '0')
    }

    fun allocate(): String = id().also { nextId++ }
}

fun interface SmsSegmenter {
    fun count(text: String): Int
}

object StandardSmsSegments : SmsSegmenter {
    private const val GSM = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val EXTENDED = "\u000c^{}\\[~]|€"

    override fun count(text: String): Int {
        val gsm = text.all { it in GSM || it in EXTENDED }
        val chunks = if (gsm) text.map { if (it in EXTENDED) 2 else 1 }
        else text.codePoints().toArray().map(Character::charCount)
        val single = if (gsm) 160 else 70
        if (chunks.sum() <= single) return 1
        val capacity = if (gsm) 153 else 67
        var parts = 1
        var used = 0
        for (size in chunks) {
            if (used + size > capacity) {
                parts++
                used = 0
            }
            used += size
        }
        return parts
    }
}

fun oneLine(text: String): String = text.replace(Regex("[\\p{Cc}\\p{Z}]+"), " ").trim()
