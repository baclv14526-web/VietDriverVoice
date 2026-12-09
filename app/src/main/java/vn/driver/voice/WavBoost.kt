package vn.driver.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.tanh

/** Đọc file WAV 16-bit do TextToSpeech tạo ra và khuếch đại bằng phần mềm (có bộ giới hạn mềm chống méo). */
object WavBoost {
    class Pcm(val rate: Int, val channels: Int, val samples: ShortArray)

    private fun le16(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, i: Int) = le16(b, i) or (le16(b, i + 2) shl 16)

    fun load(b: ByteArray): Pcm? {
        if (b.size < 44 || String(b, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        var pos = 12
        var rate = 22050; var ch = 1; var bits = 16
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val size = le32(b, pos + 4)
            if (id == "fmt ") {
                ch = le16(b, pos + 10); rate = le32(b, pos + 12); bits = le16(b, pos + 22)
            } else if (id == "data") {
                if (bits != 16 || ch !in 1..2) return null
                val start = pos + 8
                var len = size
                if (len <= 0 || start + len > b.size) len = b.size - start   // header chưa ghi đủ kích thước
                len -= len % (2 * ch)
                if (len <= 0) return null
                val arr = ShortArray(len / 2)
                ByteBuffer.wrap(b, start, len).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(arr)
                return Pcm(rate, ch, arr)
            }
            if (size < 0) return null
            pos += 8 + size + (size and 1)
        }
        return null
    }

    /** Nhân biên độ lên [gain] lần (2.0 = 200%), phần đỉnh vượt ngưỡng được nén mềm thay vì cắt cụt gây rè. */
    fun amplify(s: ShortArray, gain: Float) {
        val knee = 0.6f
        for (i in s.indices) {
            val x = s[i] / 32768f * gain
            val a = abs(x)
            val y = if (a <= knee) a else knee + (1f - knee) * tanh((a - knee) / (1f - knee))
            val out = (if (x < 0) -y else y) * 32767f
            s[i] = out.toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
