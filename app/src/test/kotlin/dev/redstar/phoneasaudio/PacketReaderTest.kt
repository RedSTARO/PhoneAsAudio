package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException

class PacketReaderTest {
    private fun packet(kind: Char, bytes: ByteArray) = ByteArrayOutputStream().apply {
        DataOutputStream(this).apply {
            writeBytes("PA$kind")
            writeShort(bytes.size)
            write(bytes)
        }
    }.toByteArray()

    @Test fun readFragmentedPacketsWithoutMixingStatusAndPcm() {
        val samples = ByteArray(960) { it.toByte() }
        val bytes = packet('S', "UP".toByteArray()) + packet('A', samples) + packet('S', "DONE".toByteArray())
        val reader = PacketReader(object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        })
        var audio = ByteArray(0)
        val events = mutableListOf<String>()
        assertNull(reader.read({ data, n -> audio = data.copyOf(n) }, events::add))
        assertArrayEquals(samples, audio)
        assertEquals(listOf("UP"), events)
    }

    @Test fun propagateExplicitError() {
        val error = packet('E', "UAC2".toByteArray())
        assertEquals("UAC2", PacketReader(error.inputStream()).read({ _, _ -> fail() }, { fail() }))
    }

    @Test fun customBlockSizeChangesBothProtocolLimits() {
        for (block in listOf(48, 111, 377, 480)) {
            val q = AudioQuality(48_000, 24)
            val cfg = AudioSessionConfig(q, AudioTuning(blockFrames = block))
            val full = ByteArray(block * 6) { (it * 11).toByte() }
            assertEquals(block * 3, cfg.micBytes)
            val source = packet('S', "UP".toByteArray()) + packet('A', full) + packet('S', "DONE".toByteArray())
            var copy: ByteArray? = null
            assertNull(PacketReader(source.inputStream(), cfg).read({ bytes, n -> copy = bytes.copyOf(n) },
                { assertEquals("UP", it) }))
            assertArrayEquals(full, copy)
            assertThrows(IOException::class.java) {
                val bad = packet('A', ByteArray(full.size + 6))
                PacketReader(bad.inputStream(), cfg).read({ _, _ -> fail() }, { fail() })
            }
        }
    }

    @Test fun rejectUnexpectedOrIncompleteFrames() {
        for (bad in listOf(packet('A', ByteArray(2)), packet('A', ByteArray(964)),
            packet('A', ByteArray(8)).copyOf(7), packet('X', ByteArray(4)), "su failed".toByteArray())) {
            assertThrows(IOException::class.java) {
                PacketReader(bad.inputStream()).read({ _, _ -> fail() }, { fail() })
            }
        }
    }

    @Test fun decodeLittleEndianSignedSamples() {
        assertEquals(1f, peak(byteArrayOf(77, 0, -128, 0, 0), 1, 4))
        assertEquals(0.5f, peak(byteArrayOf(0, 64, 0, 0), 0, 4))
        assertEquals(0f, peak(ByteArray(480), 0, 480))
    }

    @Test fun preserveAllSampleBytesAndValidateStereoAlignment() {
        for (rate in AudioQuality.sampleRates) for (bits in AudioQuality.bitDepths) {
            val q = AudioQuality(rate, bits)
            val full = ByteArray(q.stereoBytes) { (it * 31).toByte() }
            val short = full.copyOf(q.stereoFrameBytes * 3)
            val source = packet('A', full) + packet('A', short) + packet('S', "DONE".toByteArray())
            val packets = mutableListOf<ByteArray>()
            val error = PacketReader(source.inputStream(), q).read({ data, n -> packets += data.copyOf(n) }, { fail() })
            assertNull(error)
            assertEquals(2, packets.size)
            assertArrayEquals(full, packets[0])
            assertArrayEquals(short, packets[1])
            for (length in listOf(q.bytesPerSample, q.stereoBytes + q.stereoFrameBytes)) {
                val invalid = packet('A', ByteArray(length))
                assertThrows(IOException::class.java) {
                    PacketReader(invalid.inputStream(), q).read({ _, _ -> fail() }, { fail() })
                }
            }
        }
    }

    @Test fun meterDecodesPacked24AndFullRange32WithoutOverflow() {
        assertEquals(1f, peak(byteArrayOf(77, 0, 0, -128), 1, 3, 3))
        assertEquals(0.5f, peak(byteArrayOf(0, 0, -64, 1, 2, 3), 0, 6, 3))
        assertEquals(1f / 8388608f, peak(byteArrayOf(-1, -1, -1), 0, 3, 3))
        assertEquals(1f, peak(byteArrayOf(77, 0, 0, 0, -128), 1, 4, 4))
        assertEquals(0.5f, peak(byteArrayOf(0, 0, 0, 64), 0, 4, 4))
        assertEquals(1f / 2147483648f, peak(byteArrayOf(1, 0, 0, 0), 0, 4, 4))
    }
}
