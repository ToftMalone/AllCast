package com.allcast.stream

import java.io.ByteArrayOutputStream

/** H.264 helpers: Annex-B (start codes, MediaCodec's output) ↔ AVCC (length prefixes, MP4), and the SPS. */
object H264 {
    const val NAL_SLICE = 1
    const val NAL_IDR = 5
    const val NAL_SEI = 6
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    const val NAL_AUD = 9

    val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** An access unit delimiter NAL (any slice type), as MPEG-TS wants before each access unit. */
    val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1F

    /** The NAL units of an Annex-B buffer, without their start codes. */
    fun nals(annexB: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>() // index of the first payload byte after each start code
        var i = 0
        val n = annexB.size
        while (i + 2 < n) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                starts += i + 3
                i += 3
            } else i++
        }
        if (starts.isEmpty()) return if (annexB.isEmpty()) emptyList() else listOf(annexB)
        val out = ArrayList<ByteArray>(starts.size)
        for ((k, s) in starts.withIndex()) {
            var end = if (k + 1 < starts.size) starts[k + 1] - 3 else n
            // The zero of a 4-byte start code (and trailing_zero_8bits) belongs to no NAL.
            while (end > s && annexB[end - 1].toInt() == 0) end--
            if (end > s) out += annexB.copyOfRange(s, end)
        }
        return out
    }

    /**
     * Each NAL unit of an Annex-B buffer as [start] (its first byte, after the start code) and [end] (one past its last,
     * trailing zero bytes left out), without copying: the same units as [nals].
     */
    inline fun forEachNal(annexB: ByteArray, block: (start: Int, end: Int) -> Unit) {
        val n = annexB.size
        var prev = -1
        var i = 0
        while (i + 2 < n) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                if (prev >= 0) {
                    var end = i
                    while (end > prev && annexB[end - 1].toInt() == 0) end--
                    if (end > prev) block(prev, end)
                }
                prev = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (prev >= 0) {
            var end = n
            while (end > prev && annexB[end - 1].toInt() == 0) end--
            if (end > prev) block(prev, end)
        } else if (n > 0) {
            block(0, n)
        }
    }

    /** Whether [annexB] holds a NAL unit of [type], read in place. */
    fun hasNal(annexB: ByteArray, type: Int): Boolean {
        forEachNal(annexB) { s, _ -> if ((annexB[s].toInt() and 0x1F) == type) return true }
        return false
    }

    /** [au] (Annex-B) with [sps] and [pps] in front, each after a 4-byte start code: one array, filled once. */
    fun withParameterSets(sps: ByteArray, pps: ByteArray, au: ByteArray): ByteArray {
        val out = ByteArray(8 + sps.size + pps.size + au.size)
        au.copyInto(out, putParameterSets(sps, pps, out))
        return out
    }

    /**
     * Writes [sps] and [pps] at the start of [out], each after a 4-byte start code; returns where the access unit goes
     * (8 + both sizes).
     */
    fun putParameterSets(sps: ByteArray, pps: ByteArray, out: ByteArray): Int {
        START_CODE.copyInto(out, 0)
        sps.copyInto(out, 4)
        START_CODE.copyInto(out, 4 + sps.size)
        pps.copyInto(out, 8 + sps.size)
        return 8 + sps.size + pps.size
    }

    /** [head]'s bits: the access unit's first slice is an IDR one; an SPS comes before it. */
    const val HEAD_IDR = 1
    const val HEAD_SPS = 2

    /**
     * What the Annex-B access unit in [buf] (from [off], [len] bytes) starts with, read in place up to its first slice
     * ([HEAD_IDR], [HEAD_SPS]): the units before it (AUD, SEI, SPS, PPS) are short, so a frame is told from its first
     * bytes, never scanned whole nor copied.
     */
    fun head(buf: java.nio.ByteBuffer, off: Int, len: Int): Int {
        var bits = 0
        var i = off
        val end = off + len
        while (i + 3 < end) {
            if (buf.get(i).toInt() == 0 && buf.get(i + 1).toInt() == 0 && buf.get(i + 2).toInt() == 1) {
                when (val t = buf.get(i + 3).toInt() and 0x1F) {
                    NAL_SPS -> bits = bits or HEAD_SPS
                    in NAL_SLICE..NAL_IDR -> return if (t == NAL_IDR) bits or HEAD_IDR else bits
                }
                i += 3
            } else {
                i++
            }
        }
        return bits
    }

    /**
     * The SPS and PPS of [annexB] that come before its first slice (null when absent), read in place up to there: a
     * key frame's slices, nearly all of it, are not scanned.
     */
    fun leadingParameterSets(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var prev = -1 // the first byte of the unit being read
        fun finish(next: Int) {
            if (prev < 0) return
            var e = next
            while (e > prev && annexB[e - 1].toInt() == 0) e--
            if (e <= prev) return
            when (annexB[prev].toInt() and 0x1F) {
                NAL_SPS -> sps = annexB.copyOfRange(prev, e)
                NAL_PPS -> pps = annexB.copyOfRange(prev, e)
            }
        }
        val n = annexB.size
        var i = 0
        while (i + 2 < n) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
                finish(i)
                prev = i + 3
                if (prev < n && (annexB[prev].toInt() and 0x1F) in NAL_SLICE..NAL_IDR) return sps to pps
                i += 3
            } else {
                i++
            }
        }
        finish(n)
        return sps to pps
    }

    /**
     * [annexB] with the first SPS before its first slice replaced by [replace] of it (the SPS without start code);
     * [annexB] itself when there is none or [replace] gives it back unchanged.
     */
    inline fun replaceLeadingSps(annexB: ByteArray, replace: (ByteArray) -> ByteArray): ByteArray {
        val n = annexB.size
        var prev = -1
        var i = 0
        while (i <= n) {
            val boundary = i + 2 < n && annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1
            if (boundary || i == n) {
                if (prev >= 0) {
                    var e = i
                    while (e > prev && annexB[e - 1].toInt() == 0) e--
                    if (e > prev && (annexB[prev].toInt() and 0x1F) == NAL_SPS) {
                        val old = annexB.copyOfRange(prev, e)
                        val new = replace(old)
                        if (new.contentEquals(old)) return annexB
                        val out = ByteArray(n - old.size + new.size)
                        System.arraycopy(annexB, 0, out, 0, prev)
                        System.arraycopy(new, 0, out, prev, new.size)
                        System.arraycopy(annexB, e, out, prev + new.size, n - e)
                        return out
                    }
                }
                if (i == n) return annexB
                prev = i + 3
                if (prev < n && (annexB[prev].toInt() and 0x1F) in NAL_SLICE..NAL_IDR) return annexB
                i += 3
            } else {
                i++
            }
        }
        return annexB
    }

    /**
     * The size of [annexB] as AVCC (each NAL unit after a 4-byte length) without the units [skip] (a bit per NAL
     * type), read in place.
     */
    fun avccSize(annexB: ByteArray, skip: Int): Int {
        var size = 0
        forEachNal(annexB) { s, e -> if ((skip and (1 shl (annexB[s].toInt() and 0x1F))) == 0) size += 4 + e - s }
        return size
    }

    /** Writes [annexB] as AVCC into [out] at [off] (the size [avccSize] gives), the units [skip] left out; the end. */
    fun writeAvcc(annexB: ByteArray, skip: Int, out: ByteArray, off: Int): Int {
        var p = off
        forEachNal(annexB) { s, e ->
            if ((skip and (1 shl (annexB[s].toInt() and 0x1F))) == 0) {
                val l = e - s
                out[p] = (l ushr 24).toByte(); out[p + 1] = (l ushr 16).toByte(); out[p + 2] = (l ushr 8).toByte(); out[p + 3] = l.toByte()
                System.arraycopy(annexB, s, out, p + 4, l)
                p += 4 + l
            }
        }
        return p
    }

    /** The [skip] bits of the units an MP4 or AirPlay sample leaves out: AUD, SPS and PPS. */
    const val SKIP_PARAMETERS = (1 shl NAL_AUD) or (1 shl NAL_SPS) or (1 shl NAL_PPS)

    fun annexB(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(nals.sumOf { it.size + 4 })
        for (nal in nals) { out.write(START_CODE); out.write(nal) }
        return out.toByteArray()
    }

    /** [nals] each prefixed by its 4-byte big-endian length (an MP4 sample). */
    fun avcc(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(nals.sumOf { it.size + 4 })
        for (nal in nals) {
            val l = nal.size
            out.write(byteArrayOf((l ushr 24).toByte(), (l ushr 16).toByte(), (l ushr 8).toByte(), l.toByte()))
            out.write(nal)
        }
        return out.toByteArray()
    }

    /** An Annex-B access unit as an MP4 sample: AUD, SPS and PPS dropped (they live in `avcC`). */
    fun toAvccSample(annexB: ByteArray): ByteArray =
        ByteArray(avccSize(annexB, SKIP_PARAMETERS)).also { writeAvcc(annexB, SKIP_PARAMETERS, it, 0) }

    fun isKeyFrame(annexB: ByteArray): Boolean = hasNal(annexB, NAL_IDR)

    /** `avc1.PPCCLL` (RFC 6381) from an SPS without start code. */
    fun codecString(sps: ByteArray): String =
        if (sps.size < 4) "avc1.42E01F" else "avc1.%02X%02X%02X".format(sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF)

    data class Sps(
        val profileIdc: Int,
        val constraintFlags: Int,
        val levelIdc: Int,
        val width: Int,
        val height: Int,
        val chromaFormatIdc: Int,
        val bitDepthLuma: Int,
        val bitDepthChroma: Int,
    )

    /** Parses an SPS NAL (without start code); null when it is not one or is cut short. */
    fun parseSps(sps: ByteArray): Sps? = runCatching {
        if (type(sps) != NAL_SPS) return null
        val r = BitReader(unescape(sps.copyOfRange(1, sps.size)))
        val profile = r.bits(8)
        val constraints = r.bits(8)
        val level = r.bits(8)
        r.ue() // seq_parameter_set_id
        var chroma = 1
        var depthLuma = 8
        var depthChroma = 8
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = r.ue()
            if (chroma == 3) r.bits(1)
            depthLuma = r.ue() + 8
            depthChroma = r.ue() + 8
            r.bits(1) // qpprime_y_zero_transform_bypass_flag
            if (r.bits(1) == 1) {
                repeat(if (chroma != 3) 8 else 12) { i ->
                    if (r.bits(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            last = if (next == 0) last else next
                        }
                    }
                }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) {
            0 -> r.ue()
            1 -> {
                r.bits(1); r.se(); r.se()
                repeat(r.ue()) { r.se() }
            }
        }
        r.ue() // max_num_ref_frames
        r.bits(1)
        val wMbs = r.ue() + 1
        val hMapUnits = r.ue() + 1
        val frameMbsOnly = r.bits(1)
        if (frameMbsOnly == 0) r.bits(1)
        r.bits(1)
        var cropL = 0; var cropR = 0; var cropT = 0; var cropB = 0
        if (r.bits(1) == 1) { cropL = r.ue(); cropR = r.ue(); cropT = r.ue(); cropB = r.ue() }
        val subW = if (chroma == 1 || chroma == 2) 2 else 1
        val subH = if (chroma == 1) 2 else 1
        val unitX = if (chroma == 0) 1 else subW
        val unitY = (if (chroma == 0) 1 else subH) * (2 - frameMbsOnly)
        Sps(
            profile, constraints, level,
            wMbs * 16 - unitX * (cropL + cropR),
            (2 - frameMbsOnly) * hMapUnits * 16 - unitY * (cropT + cropB),
            chroma, depthLuma, depthChroma,
        )
    }.getOrNull()

    /** Removes emulation prevention bytes (00 00 03 → 00 00). */
    fun unescape(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /**
     * What an SPS says about the decoder's output order (VUI `bitstream_restriction`): how many frames may come before
     * one in output order ([maxNumReorderFrames]) and how many the decoder holds at most ([maxDecFrameBuffering]).
     */
    data class Restriction(val maxNumReorderFrames: Int, val maxDecFrameBuffering: Int)

    /**
     * Where an SPS's VUI sits, as read from its RBSP (emulation prevention bytes removed): the bit of
     * `vui_parameters_present_flag`, the bit of `bitstream_restriction_flag` (-1 without VUI) and the restriction, the
     * stream's `max_num_ref_frames` and `pic_order_cnt_type`.
     */
    internal class SpsLayout(
        val rbsp: ByteArray,
        val vuiFlagBit: Int,
        val restrictionFlagBit: Int,
        val restriction: Restriction?,
        val maxNumRefFrames: Int,
        val picOrderCntType: Int,
    )

    /** [SpsLayout] of an SPS NAL (without start code); null when it is not one or cannot be read whole. */
    internal fun spsLayout(sps: ByteArray): SpsLayout? = runCatching {
        if (type(sps) != NAL_SPS || sps.size < 4) return null
        val rbsp = unescape(sps.copyOfRange(1, sps.size))
        val r = BitReader(rbsp)
        val profile = r.bits(8)
        r.bits(16) // constraint flags, level_idc
        r.ue()
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            val chroma = r.ue()
            if (chroma == 3) r.bits(1)
            r.ue(); r.ue(); r.bits(1)
            if (r.bits(1) == 1) {
                repeat(if (chroma != 3) 8 else 12) { i ->
                    if (r.bits(1) == 1) {
                        var last = 8
                        var next = 8
                        repeat(if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            last = if (next == 0) last else next
                        }
                    }
                }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        val poc = r.ue()
        when (poc) {
            0 -> r.ue()
            1 -> {
                r.bits(1); r.se(); r.se()
                repeat(r.ue()) { r.se() }
            }
        }
        val refs = r.ue()
        r.bits(1) // gaps_in_frame_num_value_allowed_flag
        r.ue(); r.ue()
        if (r.bits(1) == 0) r.bits(1) // frame_mbs_only_flag, mb_adaptive_frame_field_flag
        r.bits(1) // direct_8x8_inference_flag
        if (r.bits(1) == 1) repeat(4) { r.ue() } // frame cropping
        val vuiFlagBit = r.pos
        if (r.bits(1) == 0) return SpsLayout(rbsp, vuiFlagBit, -1, null, refs, poc)
        if (r.bits(1) == 1 && r.bits(8) == 255) r.bits(32) // aspect ratio, sar_width/height
        if (r.bits(1) == 1) r.bits(1) // overscan
        if (r.bits(1) == 1) { r.bits(4); if (r.bits(1) == 1) r.bits(24) } // video signal type, colour description
        if (r.bits(1) == 1) { r.ue(); r.ue() } // chroma location
        if (r.bits(1) == 1) { r.bits(32); r.bits(32); r.bits(1) } // timing info
        fun hrd() {
            val count = r.ue() + 1
            r.bits(8)
            repeat(count) { r.ue(); r.ue(); r.bits(1) }
            r.bits(20)
        }
        val nal = r.bits(1) == 1
        if (nal) hrd()
        val vcl = r.bits(1) == 1
        if (vcl) hrd()
        if (nal || vcl) r.bits(1) // low_delay_hrd_flag
        r.bits(1) // pic_struct_present_flag
        val restrictionFlagBit = r.pos
        val restriction = if (r.bits(1) == 1) {
            r.bits(1); r.ue(); r.ue(); r.ue(); r.ue()
            Restriction(r.ue(), r.ue())
        } else null
        // What follows must be the RBSP's stop bit (else the SPS was not read right).
        if (r.bits(1) != 1) return null
        SpsLayout(rbsp, vuiFlagBit, restrictionFlagBit, restriction, refs, poc)
    }.getOrNull()

    /** The output-order limits an SPS states (VUI `bitstream_restriction`), null when it states none or is unreadable. */
    fun restriction(sps: ByteArray): Restriction? = spsLayout(sps)?.restriction

    /**
     * [sps] (a NAL without start code) rewritten to state [restriction] (null: none), its other fields kept bit for bit:
     * without a VUI, one is added that holds only the restriction. With no [restriction] and not [keepVui], the VUI is
     * left out altogether (as many encoders write it: the tests). Null when the SPS cannot be read.
     */
    internal fun withRestriction(sps: ByteArray, restriction: Restriction?, keepVui: Boolean = true): ByteArray? {
        val l = spsLayout(sps) ?: return null
        val w = BitWriter()
        w.copy(l.rbsp, 0, l.vuiFlagBit)
        if (restriction == null && (l.restrictionFlagBit < 0 || !keepVui)) {
            w.bits(0, 1) // no VUI, as it was
        } else {
            w.bits(1, 1)
            // The VUI's fields before the restriction as they were; without a VUI, all absent (8 flags at 0).
            if (l.restrictionFlagBit >= 0) w.copy(l.rbsp, l.vuiFlagBit + 1, l.restrictionFlagBit) else w.bits(0, 8)
            if (restriction == null) {
                w.bits(0, 1)
            } else {
                w.bits(1, 1)
                w.bits(1, 1) // motion_vectors_over_pic_boundaries_flag
                w.ue(2) // max_bytes_per_pic_denom
                w.ue(1) // max_bits_per_mb_denom
                w.ue(16); w.ue(16) // log2_max_mv_length_horizontal / vertical
                w.ue(restriction.maxNumReorderFrames)
                w.ue(restriction.maxDecFrameBuffering)
            }
        }
        w.bits(1, 1) // rbsp_stop_one_bit, then zeros to the byte
        return byteArrayOf(sps[0]) + escape(w.toByteArray())
    }

    /**
     * [sps] stating that no frame is ever reordered and the decoder holds no more than the reference frames (VUI
     * `bitstream_restriction`: `max_num_reorder_frames` 0, `max_dec_frame_buffering` = `max_num_ref_frames`): a decoder
     * then outputs each frame as soon as it is decoded. Without it a conforming decoder may hold as many frames as the
     * level allows before it shows one (4 at 1080p, 9 at 720p for level 4), and TV decoders do. What WebRTC
     * (`sps_vui_rewriter.cc`) and Moonlight do. Only for a stream without B-frames (the encoder's KEY_MAX_B_FRAMES 0).
     * [sps] itself when it already states a restriction (the encoder knows better), or cannot be read, or the rewritten
     * one would not read back the same.
     */
    fun lowLatencySps(sps: ByteArray): ByteArray {
        val l = spsLayout(sps) ?: return sps
        if (l.restriction != null) return sps
        val out = withRestriction(sps, Restriction(0, maxOf(1, l.maxNumRefFrames))) ?: return sps
        val before = parseSps(sps)
        val after = parseSps(out)
        val back = spsLayout(out)
        val same = before != null && before == after && back != null && back.maxNumRefFrames == l.maxNumRefFrames &&
            back.restriction == Restriction(0, maxOf(1, l.maxNumRefFrames))
        return if (same) out else sps
    }

    /** Adds emulation prevention bytes (00 00 0x with x ≤ 3 → 00 00 03 0x), the inverse of [unescape]. */
    fun escape(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 8)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 3) { out.write(3); zeros = 0 }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var cur = 0
        private var n = 0

        fun bits(v: Long, count: Int) {
            for (i in count - 1 downTo 0) {
                cur = (cur shl 1) or ((v ushr i).toInt() and 1)
                if (++n == 8) { out.write(cur); cur = 0; n = 0 }
            }
        }

        fun bits(v: Int, count: Int) = bits(v.toLong() and 0xFFFFFFFFL, count)

        fun ue(v: Int) {
            val x = v.toLong() + 1
            val len = 64 - java.lang.Long.numberOfLeadingZeros(x)
            bits(0L, len - 1)
            bits(x, len)
        }

        /** Bits [from] until [to] of [data], as they are. */
        fun copy(data: ByteArray, from: Int, to: Int) {
            for (p in from until to) bits((data[p ushr 3].toInt() ushr (7 - (p and 7))) and 1, 1)
        }

        /** The bits written, the last byte padded with zeros. */
        fun toByteArray(): ByteArray {
            if (n > 0) { out.write(cur shl (8 - n)); cur = 0; n = 0 }
            return out.toByteArray()
        }
    }

    private class BitReader(private val data: ByteArray) {
        var pos = 0
            private set

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[pos ushr 3].toInt() and 0xFF
                v = (v shl 1) or ((byte ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) { zeros++; if (zeros > 31) error("bad exp-golomb") }
            return ((1 shl zeros) - 1) + if (zeros > 0) bits(zeros) else 0
        }

        fun se(): Int {
            val k = ue()
            return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
        }
    }
}

/** AAC helpers: the AudioSpecificConfig (MP4 `esds`, csd-0) and ADTS headers (MPEG-TS, HLS, Cast Streaming). */
object Aac {
    val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    const val OBJECT_LC = 2

    /** Samples in one AAC-LC frame. */
    const val FRAME_SAMPLES = 1024

    data class Config(val objectType: Int, val sampleRate: Int, val frequencyIndex: Int, val channels: Int)

    /** A 2-byte AudioSpecificConfig. */
    fun config(sampleRate: Int, channels: Int, objectType: Int = OBJECT_LC): ByteArray {
        val fi = frequencyIndex(sampleRate)
        return byteArrayOf(((objectType shl 3) or (fi shr 1)).toByte(), (((fi and 1) shl 7) or (channels shl 3)).toByte())
    }

    fun frequencyIndex(sampleRate: Int): Int = SAMPLE_RATES.indexOf(sampleRate).also {
        require(it >= 0) { "sample rate $sampleRate has no AAC index" }
    }

    fun parseConfig(asc: ByteArray): Config {
        require(asc.size >= 2) { "AudioSpecificConfig too short" }
        val b0 = asc[0].toInt() and 0xFF
        val b1 = asc[1].toInt() and 0xFF
        val ot = b0 shr 3
        val fi = ((b0 and 7) shl 1) or (b1 shr 7)
        val ch = (b1 shr 3) and 0xF
        return Config(ot, SAMPLE_RATES.getOrElse(fi) { 0 }, fi, ch)
    }

    /** The 7-byte ADTS header (no CRC) of a raw frame of [payloadLength] bytes. */
    fun adtsHeader(config: Config, payloadLength: Int): ByteArray {
        val len = payloadLength + 7
        val profile = (config.objectType - 1).coerceIn(0, 3)
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            ((profile shl 6) or (config.frequencyIndex shl 2) or ((config.channels shr 2) and 1)).toByte(),
            (((config.channels and 3) shl 6) or ((len shr 11) and 3)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    fun withAdts(config: Config, raw: ByteArray): ByteArray = adtsHeader(config, raw.size) + raw

    /** Splits an ADTS stream into raw frames (header removed), and the configuration of its first header. */
    fun splitAdts(stream: ByteArray): Pair<Config?, List<ByteArray>> {
        val frames = ArrayList<ByteArray>()
        var cfg: Config? = null
        var i = 0
        while (i + 7 <= stream.size) {
            if ((stream[i].toInt() and 0xFF) != 0xFF || (stream[i + 1].toInt() and 0xF0) != 0xF0) { i++; continue }
            val protectionAbsent = stream[i + 1].toInt() and 1
            val b2 = stream[i + 2].toInt() and 0xFF
            val b3 = stream[i + 3].toInt() and 0xFF
            val len = ((b3 and 3) shl 11) or ((stream[i + 4].toInt() and 0xFF) shl 3) or ((stream[i + 5].toInt() and 0xFF) shr 5)
            val header = if (protectionAbsent == 1) 7 else 9
            if (len < header || i + len > stream.size) break
            if (cfg == null) {
                val fi = (b2 shr 2) and 0xF
                cfg = Config((b2 shr 6) + 1, SAMPLE_RATES.getOrElse(fi) { 0 }, fi, ((b2 and 1) shl 2) or (b3 shr 6))
            }
            frames += stream.copyOfRange(i + header, i + len)
            i += len
        }
        return cfg to frames
    }
}
