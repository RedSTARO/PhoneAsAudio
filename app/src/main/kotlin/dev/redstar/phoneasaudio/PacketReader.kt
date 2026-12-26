package dev.redstar.phoneasaudio

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.abs

/** Counterpart of bridge.c. Never interpret a log line or a partial packet as PCM. */
internal class PacketReader(input: InputStream, private val config: AudioSessionConfig) {
    constructor(input: InputStream, quality: AudioQuality = AudioQuality.Default) :
        this(input, AudioSessionConfig(quality, AudioTuning.Default))

    private val source = DataInputStream(input.buffered())
    private val data = ByteArray(config.stereoBytes)

    fun read(onAudio: (ByteArray, Int) -> Unit, onEvent: (String) -> Unit): String? {
        while (true) {
            if (source.readUnsignedShort() != 0x5041) throw IOException("Invalid header")
            val type = source.readUnsignedByte().toChar()
            val size = source.readUnsignedShort()
            if (size !in 1..data.size) throw IOException("Invalid packet size")
            source.readFully(data, 0, size)
            when (type) {
                'A' -> {
                    if (size % config.quality.stereoFrameBytes != 0) throw IOException("Unaligned PCM")
                    onAudio(data, size)
                }
                'S', 'E' -> {
                    val text = String(data, 0, size, Charsets.US_ASCII)
                    if (type == 'E') return text
                    if (text == "DONE") return null
                    onEvent(text)
                }
                else -> throw IOException("Invalid packet type")
            }
        }
    }
}

internal fun peak(samples: ByteArray, offset: Int, count: Int, width: Int = 2): Float {
    var peak = 0L
    for (i in offset until offset + count step width) {
        // Sign-extend only the most significant byte. Widen before abs so
        // -2147483648 in S32_LE is displayed as full scale, not silence.
        var sample = samples[i + width - 1].toInt()
        for (j in width - 2 downTo 0) sample = (sample shl 8) or (samples[i + j].toInt() and 255)
        peak = maxOf(peak, abs(sample.toLong()))
    }
    return peak.toFloat() / (1L shl (width * 8 - 1))
}
