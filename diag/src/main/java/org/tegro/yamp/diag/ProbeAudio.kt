package org.tegro.yamp.diag

import java.io.File
import java.io.FileOutputStream
import kotlin.math.sin

/**
 * The probe's audio: a WAV generated once per duration — silence (a claim with no sound) and a short tone (a real
 * decoded stream at volume 0). 16-bit PCM mono 44.1 kHz, small enough to write in a few milliseconds.
 */
object ProbeAudio {
    private const val RATE = 44_100
    private const val TONE_MS = 1_000

    fun silence(context: android.content.Context, ms: Int): File {
        val file = File(context.filesDir, "probe-silence-$ms.wav")
        if (!file.exists() || file.length() < 44) wav(file, ms, amplitude = 0.0)
        return file
    }

    fun tone(context: android.content.Context): File {
        val file = File(context.filesDir, "probe-tone.wav")
        if (!file.exists() || file.length() < 44) wav(file, TONE_MS, amplitude = 0.2)
        return file
    }

    private fun wav(file: File, ms: Int, amplitude: Double) {
        val samples = RATE * ms / 1000
        val dataBytes = samples * 2
        FileOutputStream(file).use { out ->
            fun le32(v: Int) = byteArrayOf(
                (v and 0xFF).toByte(), (v shr 8 and 0xFF).toByte(), (v shr 16 and 0xFF).toByte(), (v shr 24 and 0xFF).toByte()
            )
            fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), (v shr 8 and 0xFF).toByte())

            out.write("RIFF".toByteArray())
            out.write(le32(36 + dataBytes))
            out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray())
            out.write(le32(16))
            out.write(le16(1))          // PCM
            out.write(le16(1))          // mono
            out.write(le32(RATE))
            out.write(le32(RATE * 2))   // byte rate
            out.write(le16(2))          // block align
            out.write(le16(16))         // bits per sample
            out.write("data".toByteArray())
            out.write(le32(dataBytes))

            val buffer = ByteArray(8192)
            var i = 0
            while (i < samples) {
                var n = 0
                while (n < buffer.size / 2 && i < samples) {
                    val value = if (amplitude == 0.0) 0 else
                        (sin(2 * Math.PI * 440.0 * i / RATE) * amplitude * Short.MAX_VALUE).toInt()
                    buffer[n * 2] = (value and 0xFF).toByte()
                    buffer[n * 2 + 1] = (value shr 8 and 0xFF).toByte()
                    n++
                    i++
                }
                out.write(buffer, 0, n * 2)
            }
        }
    }
}
