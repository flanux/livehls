package com.charls.livehls

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale

/**
 * Takes encoded H.264 (Annex-B) and AAC (ADTS) frames, muxes them into MPEG-TS
 * segments of about [targetUs] each, and keeps a live playlist (live.m3u8) current.
 *
 * No Android classes are used here, so this file can be tested on a plain JVM.
 * All timestamps passed in are microseconds on one shared timeline.
 */
class HlsWriter(
    private val dir: File,
    private val hasAudio: Boolean,
    private val targetUs: Long = 2_000_000L,
    private val listSize: Int = 5,
    private val keepSize: Int = 9,
) {
    private class Seg(val index: Int, val name: String, val durSec: Double)

    private companion object {
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
    }

    private val lock = Any()
    private val counters = IntArray(0x2000)
    private val segs = ArrayDeque<Seg>()
    private var out: OutputStream? = null
    private var curIndex = 0
    private var curName = ""
    private var nextIndex = 0
    private var segStartUs = 0L
    private var lastVideoUs = 0L

    /** One encoded video access unit (SPS/PPS already prepended on keyframes). */
    fun onVideo(ptsUs: Long, key: Boolean, data: ByteArray) {
        synchronized(lock) {
            lastVideoUs = ptsUs
            if (key && (out == null || ptsUs - segStartUs >= targetUs)) {
                if (out != null) finishSegment(ptsUs)
                startSegment(ptsUs)
            }
            if (out == null) return // nothing can start before the first keyframe
            val pts90 = toTs(ptsUs)
            writePes(VIDEO_PID, videoPes(pts90, data), pts90 - 9000, key)
        }
    }

    /** One AAC frame including its 7-byte ADTS header. */
    fun onAudio(ptsUs: Long, adtsFrame: ByteArray) {
        synchronized(lock) {
            if (out == null) return
            writePes(AUDIO_PID, audioPes(toTs(ptsUs), adtsFrame), -1L, false)
        }
    }

    /** Finishes the current segment and marks the playlist as ended. */
    fun stop() {
        synchronized(lock) {
            if (out != null) finishSegment(lastVideoUs)
            writePlaylist(true)
        }
    }

    // ---------------------------------------------------------------- segments

    private fun startSegment(ptsUs: Long) {
        curIndex = nextIndex++
        curName = String.format(Locale.US, "seg%05d.ts", curIndex)
        out = BufferedOutputStream(FileOutputStream(File(dir, curName)), 64 * 1024)
        segStartUs = ptsUs
        writePat()
        writePmt()
    }

    private fun finishSegment(endUs: Long) {
        val o = out ?: return
        o.close()
        out = null
        val dur = maxOf(0.1, (endUs - segStartUs) / 1_000_000.0)
        segs.addLast(Seg(curIndex, curName, dur))
        while (segs.size > keepSize) {
            File(dir, segs.removeFirst().name).delete()
        }
        if (segs.size >= 2) writePlaylist(false)
    }

    private fun writePlaylist(ended: Boolean) {
        val listed = segs.toList().takeLast(listSize)
        if (listed.isEmpty()) return
        val target = maxOf(1, Math.ceil(listed.maxOf { it.durSec }).toInt())
        val sb = StringBuilder()
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:").append(target).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(listed.first().index).append('\n')
        for (s in listed) {
            sb.append(String.format(Locale.US, "#EXTINF:%.3f,\n", s.durSec))
            sb.append(s.name).append('\n')
        }
        if (ended) sb.append("#EXT-X-ENDLIST\n")
        val tmp = File(dir, "live.m3u8.tmp")
        tmp.writeText(sb.toString())
        tmp.renameTo(File(dir, "live.m3u8")) // rename is atomic: readers never see half a file
    }

    // ---------------------------------------------------------------- MPEG-TS

    /** 90 kHz clock, shifted by one second so PCR (which runs a bit earlier) never goes negative. */
    private fun toTs(us: Long): Long = us * 9 / 100 + 90_000

    private fun sink(): OutputStream = out!!

    private fun writePat() {
        val s = ByteArrayOutputStream()
        s.write(0x00)                       // table_id: PAT
        s.write(0xB0); s.write(13)          // section_syntax_indicator + length (13)
        s.write(0x00); s.write(0x01)        // transport_stream_id
        s.write(0xC1)                       // version 0, current
        s.write(0x00); s.write(0x00)        // section numbers
        s.write(0x00); s.write(0x01)        // program_number 1
        s.write(0xE0 or (PMT_PID shr 8)); s.write(PMT_PID and 0xFF)
        writePsi(0, withCrc(s.toByteArray()))
    }

    private fun writePmt() {
        val streams = if (hasAudio) 2 else 1
        val len = 9 + 5 * streams + 4
        val s = ByteArrayOutputStream()
        s.write(0x02)                       // table_id: PMT
        s.write(0xB0 or (len shr 8)); s.write(len and 0xFF)
        s.write(0x00); s.write(0x01)        // program_number
        s.write(0xC1)
        s.write(0x00); s.write(0x00)
        s.write(0xE0 or (VIDEO_PID shr 8)); s.write(VIDEO_PID and 0xFF) // PCR pid = video
        s.write(0xF0); s.write(0x00)        // program_info_length 0
        s.write(0x1B)                       // H.264
        s.write(0xE0 or (VIDEO_PID shr 8)); s.write(VIDEO_PID and 0xFF)
        s.write(0xF0); s.write(0x00)
        if (hasAudio) {
            s.write(0x0F)                   // AAC in ADTS
            s.write(0xE0 or (AUDIO_PID shr 8)); s.write(AUDIO_PID and 0xFF)
            s.write(0xF0); s.write(0x00)
        }
        writePsi(PMT_PID, withCrc(s.toByteArray()))
    }

    private fun withCrc(section: ByteArray): ByteArray {
        var crc = -1 // 0xFFFFFFFF
        for (b in section) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return section + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
    }

    private fun writePsi(pid: Int, section: ByteArray) {
        val pkt = ByteArray(188)
        java.util.Arrays.fill(pkt, 0xFF.toByte())
        pkt[0] = 0x47
        pkt[1] = (0x40 or (pid shr 8)).toByte()
        pkt[2] = pid.toByte()
        val cc = counters[pid]
        counters[pid] = (cc + 1) and 0xF
        pkt[3] = (0x10 or cc).toByte()
        pkt[4] = 0 // pointer_field
        System.arraycopy(section, 0, pkt, 5, section.size)
        sink().write(pkt)
    }

    private fun putTimestamp(b: ByteArray, off: Int, prefix: Int, ts: Long) {
        b[off] = (prefix or (((ts shr 30) and 7L).toInt() shl 1) or 1).toByte()
        b[off + 1] = (ts shr 22).toByte()
        b[off + 2] = ((((ts shr 15) and 0x7FL).toInt() shl 1) or 1).toByte()
        b[off + 3] = (ts shr 7).toByte()
        b[off + 4] = (((ts and 0x7FL).toInt() shl 1) or 1).toByte()
    }

    private fun videoPes(pts90: Long, data: ByteArray): ByteArray {
        val b = ByteArray(14 + data.size)
        b[2] = 1
        b[3] = 0xE0.toByte()          // stream id: video 0
        // b[4], b[5] = 0: PES length 0 means "unbounded", allowed for video in TS
        b[6] = 0x84.toByte()          // marker + data alignment
        b[7] = 0x80.toByte()          // PTS only
        b[8] = 5                      // header data length
        putTimestamp(b, 9, 0x20, pts90)
        System.arraycopy(data, 0, b, 14, data.size)
        return b
    }

    private fun audioPes(pts90: Long, data: ByteArray): ByteArray {
        val b = ByteArray(14 + data.size)
        b[2] = 1
        b[3] = 0xC0.toByte()          // stream id: audio 0
        val len = 8 + data.size
        b[4] = (len shr 8).toByte()
        b[5] = len.toByte()
        b[6] = 0x84.toByte()
        b[7] = 0x80.toByte()
        b[8] = 5
        putTimestamp(b, 9, 0x20, pts90)
        System.arraycopy(data, 0, b, 14, data.size)
        return b
    }

    /**
     * Cuts one PES packet into 188-byte TS packets. The first packet may carry an
     * adaptation field with PCR and the random-access flag; the last one is padded
     * with adaptation-field stuffing so every packet is exactly 188 bytes.
     */
    private fun writePes(pid: Int, pes: ByteArray, pcr: Long, randomAccess: Boolean) {
        val o = sink()
        val pkt = ByteArray(188)
        var offset = 0
        var first = true
        while (offset < pes.size) {
            val remaining = pes.size - offset
            val hasPcr = first && pcr >= 0
            val wantAf = first && (hasPcr || randomAccess)
            val afMin = if (!wantAf) 0 else if (hasPcr) 8 else 2
            val room = 184 - afMin
            val payloadLen: Int
            val afTotal: Int
            if (remaining >= room) {
                payloadLen = room
                afTotal = afMin
            } else {
                payloadLen = remaining
                afTotal = 184 - remaining
            }

            java.util.Arrays.fill(pkt, 0xFF.toByte())
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            pkt[2] = pid.toByte()
            val cc = counters[pid]
            counters[pid] = (cc + 1) and 0xF
            pkt[3] = ((if (afTotal > 0) 0x30 else 0x10) or cc).toByte()

            if (afTotal > 0) {
                pkt[4] = (afTotal - 1).toByte()
                if (afTotal > 1) {
                    var flags = 0
                    if (first && randomAccess) flags = flags or 0x40
                    if (hasPcr) flags = flags or 0x10
                    pkt[5] = flags.toByte()
                    if (hasPcr) {
                        pkt[6] = (pcr shr 25).toByte()
                        pkt[7] = (pcr shr 17).toByte()
                        pkt[8] = (pcr shr 9).toByte()
                        pkt[9] = (pcr shr 1).toByte()
                        pkt[10] = ((((pcr and 1L).toInt()) shl 7) or 0x7E).toByte()
                        pkt[11] = 0
                    }
                }
            }
            System.arraycopy(pes, offset, pkt, 4 + afTotal, payloadLen)
            o.write(pkt)
            offset += payloadLen
            first = false
        }
    }
}

/** 7-byte ADTS header for one AAC-LC frame (44.1 kHz, stereo) whose raw payload is [payloadLen] bytes. */
fun adtsHeader(payloadLen: Int): ByteArray {
    val len = payloadLen + 7
    val profile = 2        // AAC-LC
    val freqIdx = 4        // 44100 Hz
    val channels = 2
    return byteArrayOf(
        0xFF.toByte(),
        0xF1.toByte(),
        (((profile - 1) shl 6) or (freqIdx shl 2) or (channels shr 2)).toByte(),
        (((channels and 3) shl 6) or (len shr 11)).toByte(),
        ((len shr 3) and 0xFF).toByte(),
        ((((len and 7) shl 5)) or 0x1F).toByte(),
        0xFC.toByte(),
    )
}
