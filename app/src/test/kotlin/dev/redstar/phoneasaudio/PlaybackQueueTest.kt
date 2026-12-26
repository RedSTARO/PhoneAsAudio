package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PlaybackQueueTest {
    @Test fun keepSamplesThroughBurstWritesAndRingWrap() {
        for (rate in AudioQuality.sampleRates) for (depth in AudioQuality.bitDepths) {
            val q = AudioQuality(rate, depth)
            val fifo = PlaybackQueue(q)
            val data = ByteArray(q.stereoBytes)
            val out = ByteArray(q.stereoBytes)
            val expected = ByteArrayOutputStream()
            val received = ByteArrayOutputStream()
            // Approximate the phone's 40 ms mixer cycle. Readers and writers use
            // different boundaries; PacketReader reuses its buffer on every read.
            repeat(8) {
                repeat(if (rate > 96_000) 16 else 8) { index ->
                    val n = data.size - (index % 5) * q.stereoFrameBytes
                    for (i in 0 until n) data[i] = ((i * 37 + expected.size()) % 251).toByte()
                    expected.write(data, 0, n)
                    fifo.offer(data, n)
                    data.fill(0)
                }
                while (true) {
                    val n = fifo.take(out, 0)
                    if (n == 0) break
                    assertEquals(0, n % q.stereoFrameBytes)
                    received.write(out, 0, n)
                }
            }
            assertEquals(0L, fifo.discardedFrames)
            assertArrayEquals(expected.toByteArray(), received.toByteArray())
        }
    }

    @Test fun stalledSinkDoesNotDiscardRemainderOrPlayBeforePriming() {
        val q = AudioQuality(192_000, 32)
        val writer = PlaybackWriter(q.stereoFrameBytes, 15_360)
        val received = ByteArrayOutputStream()
        val data = ByteArray(40 * q.stereoBytes) { ((it * 3) % 251).toByte() }
        var starts = 0
        var waits = 0
        for (block in 0 until 40) {
            writer.write(q.stereoBytes, { offset, length ->
                if (block == 34 && waits < 20) 0 else {
                    val n = minOf(37 * q.stereoFrameBytes, length)
                    received.write(data, block * q.stereoBytes + offset, n)
                    n
                }
            }, {
                assertEquals(q.stereoBytes * 32, received.size())
                starts++
            }, { false }, { waits++ })
        }
        assertEquals(1, starts)
        assertEquals(20, waits) // 40 ms of zero writes, longer than the old 12 ms deadline
        assertArrayEquals(data, received.toByteArray())
    }

    @Test fun boundedOverflowNeverSplitsPackedSamples() {
        val q = AudioQuality(44_100, 24)
        val fifo = PlaybackQueue(q)
        val capacity = 7056 * 6
        val original = ByteArray(capacity + 42) { it.toByte() }
        fifo.offer(original, capacity)
        fifo.offer(original.copyOfRange(capacity, original.size), 42)
        assertEquals(7L, fifo.discardedFrames)
        val out = ByteArray(capacity)
        assertEquals(capacity, fifo.take(out, 0))
        assertArrayEquals(original.copyOfRange(42, original.size), out)
        assertThrows(IllegalArgumentException::class.java) { fifo.offer(out, 5) }
        assertThrows(IllegalStateException::class.java) {
            PlaybackWriter(6, 1).write(6, { _, _ -> 4 }, {}, { false }, {})
        }
    }

    @Test fun stopReleasesWaiterAndCancelsStalledWriter() {
        val fifo = PlaybackQueue(AudioQuality.Default)
        val ready = CountDownLatch(1)
        var result = 0
        val worker = thread {
            ready.countDown()
            result = fifo.take(ByteArray(960), 5000)
        }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        PlaybackWriter(4, 240).write(960, { _, _ -> 0 }, {}, { fifo.stopped }, { fifo.stop() })
        worker.join(1000)
        assertFalse(worker.isAlive)
        assertEquals(-1, result)
        fifo.offer(ByteArray(4), 4)
        assertEquals(-1, fifo.take(ByteArray(4), 0))
    }

    @Test fun feedbackFollowsSlowClockDriftNotIndividualMixerBursts() {
        for (rate in AudioQuality.sampleRates) {
            val clock = PlaybackClock(rate)
            var frames = 0xFFFF_FFF0L
            fun fill(ms: Int, queueMs: Int = 0) {
                frames += rate / 40
                clock.observe(frames, (frames - rate * ms / 1000).toInt(), rate / 5, rate * queueMs / 1000)
            }
            repeat(20) { fill(60); fill(100) }
            assertEquals('K', clock.command)
            repeat(39) { fill(43) }
            assertEquals('K', clock.command)
            fill(43)
            assertEquals('+', clock.command)
            repeat(40) { fill(100, 40) }
            assertEquals('-', clock.command)
            clock.observe(frames, (frames + 10).toInt(), rate / 5, 0)
            assertEquals('K', clock.command)
            assertEquals(0, clock.meanMs)
        }
    }

    @Test fun threeHourVirtualPlaybackWithIndependentUsbAndMediaClocks() {
        val rate = 192_000
        for (drift in listOf(-250, 250)) {
            val clock = PlaybackClock(rate)
            var reserveMs = 100.0
            var frames = 0L
            repeat(3 * 3600) {
                val ppm = when (clock.command) { '+' -> 500; '-' -> -500; else -> 0 }
                reserveMs += (drift + ppm) / 1000.0
                repeat(40) { tick ->
                    frames += rate / 40
                    val depth = (reserveMs - (tick * 25 % 40)) * rate / 1000
                    assertTrue(depth > 0 && depth < rate * 0.14)
                    clock.observe(frames, (frames - depth.toLong()).toInt(), rate * 14 / 100, 0)
                }
            }
        }
    }

    @Test fun arbitraryPrimingStartsInsideBlockWithoutLosingFrames() {
        val writer = PlaybackWriter(6, 221)
        var bytes = 0
        var starts = 0
        writer.write(441 * 6, { offset, remaining ->
            assertEquals(bytes, offset)
            minOf(39 * 6, remaining).also { bytes += it }
        }, { starts++; assertEquals(221 * 6, bytes) }, { false }, { fail() })
        assertEquals(1, starts)
        assertEquals(441 * 6, bytes)
    }

    @Test fun customQueueLengthAndFeedbackAreIndependent() {
        val fifo = PlaybackQueue(AudioQuality(48_000, 24), queueFrames = 480)
        val packet = ByteArray(240 * 6)
        repeat(3) { fifo.offer(packet, packet.size) }
        assertEquals(480, fifo.queuedFrames)
        assertEquals(240L, fifo.discardedFrames)
        val short = PlaybackClock(48_000, prebufferMs = 20)
        val long = PlaybackClock(48_000, prebufferMs = 150)
        val off = PlaybackClock(48_000, prebufferMs = 100, enabled = false)
        for (clock in listOf(short, long, off)) repeat(40) { clock.observe(960, 0, 4800, 0) }
        assertEquals('K', short.command)
        assertEquals('+', long.command)
        assertEquals('K', off.command)
        assertEquals(20, off.meanMs)
        repeat(40) { short.observe(1920, 0, 4800, 0) }
        assertEquals('-', short.command)
    }
}
