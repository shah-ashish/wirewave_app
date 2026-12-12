package com.wirewave.features.speaker

import java.util.TreeMap

enum class LatencyMode(val targetMs: Int, val label: String) {
    LOW(40, "Low (40 ms)"),
    BALANCED(80, "Balanced (80 ms)"),
    STABLE(140, "Stable (140 ms)")
}

/**
 * Sequence-aware UDP jitter buffer.
 * Reorders minor out-of-order packets, prerolls to [targetPackets], drops excessive
 * backlog to cap latency, and outputs smooth silence on packet loss.
 */
class JitterBuffer(initialMode: LatencyMode = LatencyMode.BALANCED) {
    private val lock = Any()
    private val queue = TreeMap<Long, ByteArray>()
    private val silencePacket = ByteArray(LaudPacket.PCM_BYTES_PER_PACKET)
    private val fadePacket = ByteArray(LaudPacket.PCM_BYTES_PER_PACKET)
    private var previousPcm = silencePacket
    private var prerolling = true
    private var nextSeq: Long? = null
    private var basePackets = msToPackets(initialMode.targetMs)
    private var targetPackets = basePackets
    private var cleanPackets = 0
    private var latePackets = 0L
    private var droppedPackets = 0L
    private var concealedPackets = 0L
    private var rebufferCount = 0L

    data class Stats(val late: Long, val dropped: Long, val concealed: Long, val rebuffers: Long)

    fun stats(): Stats = synchronized(lock) {
        Stats(latePackets, droppedPackets, concealedPackets, rebufferCount)
    }

    fun setLatencyMode(mode: LatencyMode) {
        synchronized(lock) {
            basePackets = msToPackets(mode.targetMs)
            targetPackets = basePackets
            cleanPackets = 0
        }
    }

    fun push(packet: LaudPacket) {
        synchronized(lock) {
            val expected = nextSeq
            if (expected != null && packet.sequence < expected) {
                latePackets++
                return
            }
            queue[packet.sequence] = packet.pcmBytes
            val maxPackets = targetPackets + 8
            while (queue.size > maxPackets) {
                val dropped = queue.pollFirstEntry()
                nextSeq = dropped?.key?.plus(1L)
                droppedPackets++
            }
            if (prerolling && queue.size >= targetPackets) {
                prerolling = false
                nextSeq = queue.firstKey()
            }
        }
    }

    fun popNext(): ByteArray {
        synchronized(lock) {
            if (prerolling) return silencePacket
            val seq = nextSeq ?: return silencePacket
            val exact = queue.remove(seq)
            if (exact != null) {
                nextSeq = seq + 1L
                cleanPackets++
                if (cleanPackets >= CLEAN_PACKETS_PER_ADJUSTMENT) {
                    targetPackets = (targetPackets - 1).coerceAtLeast(basePackets)
                    // Trim one silent slot when backlog persists, without cutting audible PCM.
                    if (queue.size > targetPackets + 2 && exact.all { it == 0.toByte() }) {
                        val following = queue.remove(seq + 1L)
                        if (following != null) {
                            nextSeq = seq + 2L
                            cleanPackets = 0
                            previousPcm = following
                            return following
                        }
                    }
                    cleanPackets = 0
                }
                previousPcm = exact
                return exact
            }
            cleanPackets = 0
            concealedPackets++
            if (queue.isEmpty()) {
                rebufferCount++
                targetPackets = (targetPackets + 2).coerceAtMost(basePackets + 8)
                prerolling = true
            }
            nextSeq = seq + 1L
            return fadeToSilence()
        }
    }

    private fun fadeToSilence(): ByteArray {
        if (previousPcm === silencePacket) return silencePacket
        val lastFrame = previousPcm.size - 4
        for (channelOffset in 0..2 step 2) {
            val offset = lastFrame + channelOffset
            val sample = (previousPcm[offset + 1].toInt() shl 8) or
                (previousPcm[offset].toInt() and 0xFF)
            for (frame in 0 until LaudPacket.FRAMES_PER_PACKET) {
                val remaining = LaudPacket.FRAMES_PER_PACKET - 1 - frame
                val value = sample * remaining / (LaudPacket.FRAMES_PER_PACKET - 1)
                val output = frame * 4 + channelOffset
                fadePacket[output] = value.toByte()
                fadePacket[output + 1] = (value shr 8).toByte()
            }
        }
        previousPcm = silencePacket
        return fadePacket
    }

    fun clear() {
        synchronized(lock) {
            queue.clear()
            prerolling = true
            nextSeq = null
            previousPcm = silencePacket
            targetPackets = basePackets
            cleanPackets = 0
            latePackets = 0
            droppedPackets = 0
            concealedPackets = 0
            rebufferCount = 0
        }
    }

    companion object {
        private const val MS_PER_PACKET = 5.333f
        private const val CLEAN_PACKETS_PER_ADJUSTMENT = 560
        private fun msToPackets(ms: Int): Int = (ms / MS_PER_PACKET).toInt().coerceIn(4, 40)
    }
}
