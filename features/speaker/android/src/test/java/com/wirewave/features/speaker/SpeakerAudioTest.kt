package com.wirewave.features.speaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpeakerAudioTest {
    @Test
    fun `empty queue raises the refill threshold and rejects expired audio`() {
        val buffer = JitterBuffer(LatencyMode.LOW)
        val pcm = ByteArray(LaudPacket.PCM_BYTES_PER_PACKET) { 42 }
        fun push(sequence: Long) {
            buffer.push(LaudPacket(0, 2, 1, sequence, sequence * 256, pcm))
        }
        for (sequence in 0L..6L) push(sequence)
        repeat(7) { assertEquals(42.toByte(), buffer.popNext()[0]) }
        buffer.popNext()

        for (sequence in 7L..15L) push(sequence)
        assertEquals(0.toByte(), buffer.popNext()[0])
        push(16)
        assertEquals(42.toByte(), buffer.popNext()[0])
        assertEquals(1L, buffer.stats().late)
        assertEquals(1L, buffer.stats().rebuffers)
    }

    @Test
    fun `first missing packet fades the last stereo sample to silence`() {
        val buffer = JitterBuffer(LatencyMode.LOW)
        val pcm = ByteArray(LaudPacket.PCM_BYTES_PER_PACKET)
        pcm[pcm.size - 4] = 100
        pcm[pcm.size - 2] = 50
        for (sequence in 0L..6L) {
            buffer.push(LaudPacket(0, 2, 1, sequence, sequence * 256, pcm))
        }
        for (sequence in 9L..10L) {
            buffer.push(LaudPacket(0, 2, 1, sequence, sequence * 256, pcm))
        }
        repeat(7) { buffer.popNext() }

        val fade = buffer.popNext().copyOf()
        assertEquals(100.toByte(), fade[0])
        assertEquals(50.toByte(), fade[2])
        assertEquals(0.toByte(), fade[fade.size - 4])
        assertEquals(0.toByte(), buffer.popNext()[0])
    }

    @Test
    fun `laud parser decodes big-endian header and pcm payload`() {
        val raw = ByteBuffer.allocate(LaudPacket.HEADER_BYTES + 8)
            .order(ByteOrder.BIG_ENDIAN)
            .put("LAUD".toByteArray())
            .put(1.toByte())
            .put(0.toByte())
            .put(2.toByte())
            .put(1.toByte())
            .putInt(42)
            .putLong(1024L)
            .put(ByteArray(8) { 7 })
            .array()

        val parsed = LaudPacket.decode(raw)
        assertNotNull(parsed)
        assertEquals(42L, parsed?.sequence)
        assertEquals(1024L, parsed?.timestampFrames)
        assertEquals(8, parsed?.pcmBytes?.size)
    }

    @Test
    fun `jitter buffer reorders out-of-order udp packets`() {
        val jb = JitterBuffer(LatencyMode.LOW)
        fun pkt(seq: Long, marker: Byte) = LaudPacket(
            flags = 0,
            channels = 2,
            sampleFormat = 1,
            sequence = seq,
            timestampFrames = seq * 256,
            pcmBytes = ByteArray(LaudPacket.PCM_BYTES_PER_PACKET) { marker }
        )

        // Push enough packets to clear preroll with seq 2 arriving before seq 1.
        jb.push(pkt(0, 10))
        jb.push(pkt(2, 30))
        jb.push(pkt(1, 20))
        for (i in 3L..10L) jb.push(pkt(i, (i + 10).toByte()))

        assertEquals(10.toByte(), jb.popNext()[0])
        assertEquals(20.toByte(), jb.popNext()[0])
        assertEquals(30.toByte(), jb.popNext()[0])
    }
}
