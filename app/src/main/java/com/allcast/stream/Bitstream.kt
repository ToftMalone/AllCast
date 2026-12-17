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

    internal class BitWriter {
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

    internal class BitReader(private val data: ByteArray) {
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

/**
 * HEVC (H.265, ITU-T H.265) helpers for the encoder's Annex-B output: NAL unit types (two-byte headers, the type in
 * bits 1-6 of the first), the parameter sets (VPS, SPS, PPS), the SPS's fields, the RFC 6381 / ISO 14496-15 Annex E
 * codec string, the level a size and rate need (H.265 table A.8), and AirPlay's `hvc1` sample entry (ISO 14496-15
 * §8.3.3 `HEVCDecoderConfigurationRecord`). Written from the standards; Annex-B framing is [H264.forEachNal]'s.
 */
object H265 {
    const val NAL_IDR_W_RADL = 19
    const val NAL_IDR_N_LP = 20
    const val NAL_CRA = 21
    const val NAL_VPS = 32
    const val NAL_SPS = 33
    const val NAL_PPS = 34
    const val NAL_AUD = 35

    fun type(first: Byte): Int = (first.toInt() ushr 1) and 0x3F

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) -1 else type(nal[0])

    /** A picture a decoder can start from: IDR (19, 20) or CRA (21); BLA (16-18) too. */
    fun isKey(type: Int): Boolean = type in 16..21

    /** Slices (VCL units): types 0 to 31. */
    private fun isSlice(type: Int) = type in 0..31

    /** [head]'s bits: the access unit's first slice starts a clean picture; a VPS or SPS comes before it. */
    const val HEAD_KEY = 1
    const val HEAD_PARAMETERS = 2

    /** What the Annex-B access unit in [buf] (from [off], [len] bytes) starts with, read in place up to its first slice. */
    fun head(buf: java.nio.ByteBuffer, off: Int, len: Int): Int {
        var bits = 0
        var i = off
        val end = off + len
        while (i + 3 < end) {
            if (buf.get(i).toInt() == 0 && buf.get(i + 1).toInt() == 0 && buf.get(i + 2).toInt() == 1) {
                val t = type(buf.get(i + 3))
                if (t == NAL_VPS || t == NAL_SPS) bits = bits or HEAD_PARAMETERS
                if (isSlice(t)) return if (isKey(t)) bits or HEAD_KEY else bits
                i += 3
            } else {
                i++
            }
        }
        return bits
    }

    /** The parameter sets of [annexB] (each null when absent) that come before its first slice. */
    data class ParameterSets(val vps: ByteArray?, val sps: ByteArray?, val pps: ByteArray?)

    fun leadingParameterSets(annexB: ByteArray): ParameterSets {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        H264.forEachNal(annexB) { s, e ->
            when (type(annexB[s])) {
                NAL_VPS -> vps = annexB.copyOfRange(s, e)
                NAL_SPS -> sps = annexB.copyOfRange(s, e)
                NAL_PPS -> pps = annexB.copyOfRange(s, e)
                in 0..31 -> return ParameterSets(vps, sps, pps)
            }
        }
        return ParameterSets(vps, sps, pps)
    }

    /** Writes [vps], [sps] and [pps] at the start of [out], each after a 4-byte start code; returns where the rest goes. */
    fun putParameterSets(vps: ByteArray, sps: ByteArray, pps: ByteArray, out: ByteArray): Int {
        var p = 0
        for (nal in arrayOf(vps, sps, pps)) {
            H264.START_CODE.copyInto(out, p)
            nal.copyInto(out, p + 4)
            p += 4 + nal.size
        }
        return p
    }

    /** The units an AirPlay picture leaves out (they go in the codec packet's `hvcC`): VPS, SPS, PPS and AUD. */
    private fun skipped(type: Int) = type in NAL_VPS..NAL_AUD

    /** The size of [annexB] with 4-byte lengths instead of start codes, VPS, SPS, PPS and AUD left out. */
    fun lengthPrefixedSize(annexB: ByteArray): Int {
        var size = 0
        H264.forEachNal(annexB) { s, e -> if (!skipped(type(annexB[s]))) size += 4 + e - s }
        return size
    }

    /** Writes [annexB] with 4-byte lengths into [out] at [off] (the size [lengthPrefixedSize] gives); the end. */
    fun writeLengthPrefixed(annexB: ByteArray, out: ByteArray, off: Int): Int {
        var p = off
        H264.forEachNal(annexB) { s, e ->
            if (!skipped(type(annexB[s]))) {
                val l = e - s
                out[p] = (l ushr 24).toByte(); out[p + 1] = (l ushr 16).toByte(); out[p + 2] = (l ushr 8).toByte(); out[p + 3] = l.toByte()
                System.arraycopy(annexB, s, out, p + 4, l)
                p += 4 + l
            }
        }
        return p
    }

    /** The SPS fields Allcast reads: its profile, tier and level, the picture's size, and how many frames it reorders. */
    data class Sps(
        val profileSpace: Int,
        val highTier: Boolean,
        val profileIdc: Int,
        /** general_profile_compatibility_flag[0..31], flag 0 in the top bit. */
        val compatibility: Int,
        /** The 48 constraint bits (progressive_source_flag first), 6 bytes. */
        val constraints: ByteArray,
        val levelIdc: Int,
        val maxSubLayersMinus1: Int,
        val temporalIdNesting: Boolean,
        val chromaFormatIdc: Int,
        val bitDepthLumaMinus8: Int,
        val bitDepthChromaMinus8: Int,
        /** The picture's size, the conformance window taken off. */
        val width: Int,
        val height: Int,
        /** sps_max_num_reorder_pics of the highest sub-layer: 0 when every frame is shown as it is decoded. */
        val maxNumReorderPics: Int?,
    )

    /** Parses an SPS NAL (without start code); null when it is not one or is cut short. */
    fun parseSps(sps: ByteArray): Sps? = runCatching {
        if (sps.size < 15 || type(sps) != NAL_SPS) return null
        val rbsp = H264.unescape(sps.copyOfRange(2, sps.size))
        if (rbsp.size < 13) return null
        val r = H264.BitReader(rbsp)
        r.bits(4) // sps_video_parameter_set_id
        val maxSub = r.bits(3)
        val nesting = r.bits(1) == 1
        val space = r.bits(2)
        val tier = r.bits(1) == 1
        val profile = r.bits(5)
        val compat = (r.bits(16) shl 16) or r.bits(16)
        val constraints = ByteArray(6) { r.bits(8).toByte() }
        val level = r.bits(8)
        val profilePresent = BooleanArray(maxSub)
        val levelPresent = BooleanArray(maxSub)
        for (i in 0 until maxSub) { profilePresent[i] = r.bits(1) == 1; levelPresent[i] = r.bits(1) == 1 }
        if (maxSub > 0) for (i in maxSub until 8) r.bits(2)
        for (i in 0 until maxSub) {
            if (profilePresent[i]) { r.bits(32); r.bits(32); r.bits(24) }
            if (levelPresent[i]) r.bits(8)
        }
        r.ue() // sps_seq_parameter_set_id
        val chroma = r.ue()
        if (chroma > 3) return null
        val separate = chroma == 3 && r.bits(1) == 1
        var w = r.ue()
        var h = r.ue()
        if (r.bits(1) == 1) {
            val subW = if (!separate && chroma in 1..2) 2 else 1
            val subH = if (!separate && chroma == 1) 2 else 1
            val l = r.ue(); val ri = r.ue(); val t = r.ue(); val b = r.ue()
            w -= (l + ri) * subW
            h -= (t + b) * subH
        }
        val lumaDepth = r.ue()
        val chromaDepth = r.ue()
        if (w <= 0 || h <= 0 || lumaDepth > 7 || chromaDepth > 7) return null
        val reorder = runCatching {
            r.ue() // log2_max_pic_order_cnt_lsb_minus4
            val all = r.bits(1) == 1
            var last = 0
            for (i in (if (all) 0 else maxSub)..maxSub) {
                r.ue() // sps_max_dec_pic_buffering_minus1
                last = r.ue()
                r.ue() // sps_max_latency_increase_plus1
            }
            last
        }.getOrNull()
        Sps(space, tier, profile, compat, constraints, level, maxSub, nesting, chroma, lumaDepth, chromaDepth, w, h, reorder)
    }.getOrNull()

    /**
     * `hev1.…` (RFC 6381 with ISO 14496-15 Annex E) from an SPS: profile space and profile, the compatibility flags in
     * reverse bit order (hex), the tier and level, then the constraint bytes in hex (trailing zero bytes left out).
     * Main 4.0 progressive: `hev1.1.6.L120.B0`.
     */
    fun codecString(sps: ByteArray): String {
        val p = parseSps(sps) ?: return "hev1.1.6.L120.B0"
        val space = if (p.profileSpace == 0) "" else ('A' + p.profileSpace - 1).toString()
        val compat = Integer.toHexString(Integer.reverse(p.compatibility)).uppercase()
        val bytes = p.constraints.map { it.toInt() and 0xFF }.dropLastWhile { it == 0 }
        val tail = bytes.joinToString("") { ".%X".format(it) }
        return "hev1.$space${p.profileIdc}.$compat.${if (p.highTier) "H" else "L"}${p.levelIdc}$tail"
    }

    /**
     * Where an SPS's sub-layer ordering info sits in its RBSP (emulation prevention bytes removed): for each sub-layer
     * it states, the bits of `sps_max_num_reorder_pics` ([reorderAt], until [reorderEnd]) and its value, with
     * `sps_max_dec_pic_buffering_minus1`; and the bit of `rbsp_stop_one_bit` ([stopBit]).
     */
    internal class ReorderLayout(
        val rbsp: ByteArray,
        val reorderAt: IntArray,
        val reorderEnd: IntArray,
        val reorder: IntArray,
        val decPicBufferingMinus1: IntArray,
        val stopBit: Int,
    )

    /** profile_tier_level(1, [maxSub]) (H.265 7.3.3), read past. */
    private fun skipProfileTierLevel(r: H264.BitReader, maxSub: Int) {
        r.bits(8); r.bits(32); r.bits(32); r.bits(16); r.bits(8) // general profile, compatibility, constraints, level
        val profilePresent = BooleanArray(maxSub)
        val levelPresent = BooleanArray(maxSub)
        for (i in 0 until maxSub) { profilePresent[i] = r.bits(1) == 1; levelPresent[i] = r.bits(1) == 1 }
        if (maxSub > 0) for (i in maxSub until 8) r.bits(2)
        for (i in 0 until maxSub) {
            if (profilePresent[i]) { r.bits(32); r.bits(32); r.bits(24) }
            if (levelPresent[i]) r.bits(8)
        }
    }

    /** [ReorderLayout] of an SPS NAL (without start code); null when it is not one or cannot be read that far. */
    internal fun reorderLayout(sps: ByteArray): ReorderLayout? = runCatching {
        if (sps.size < 15 || type(sps) != NAL_SPS) return null
        val rbsp = H264.unescape(sps.copyOfRange(2, sps.size))
        val r = H264.BitReader(rbsp)
        r.bits(4) // sps_video_parameter_set_id
        val maxSub = r.bits(3)
        r.bits(1) // sps_temporal_id_nesting_flag
        skipProfileTierLevel(r, maxSub)
        r.ue() // sps_seq_parameter_set_id
        val chroma = r.ue()
        if (chroma > 3) return null
        if (chroma == 3) r.bits(1)
        r.ue(); r.ue() // pic_width/height_in_luma_samples
        if (r.bits(1) == 1) repeat(4) { r.ue() } // conformance window
        r.ue(); r.ue() // bit depths
        r.ue() // log2_max_pic_order_cnt_lsb_minus4
        orderingInfo(rbsp, r, maxSub)
    }.getOrNull()

    /**
     * [ReorderLayout] of a VPS NAL (without start code: H.265 7.3.2.1, `vps_max_num_reorder_pics` and
     * `vps_max_dec_pic_buffering_minus1`); null when it is not one or cannot be read that far.
     */
    internal fun vpsReorderLayout(vps: ByteArray): ReorderLayout? = runCatching {
        if (vps.size < 15 || type(vps) != NAL_VPS) return null
        val rbsp = H264.unescape(vps.copyOfRange(2, vps.size))
        val r = H264.BitReader(rbsp)
        r.bits(4) // vps_video_parameter_set_id
        r.bits(2) // vps_base_layer_internal_flag, vps_base_layer_available_flag
        r.bits(6) // vps_max_layers_minus1
        val maxSub = r.bits(3)
        r.bits(1) // vps_temporal_id_nesting_flag
        if (r.bits(16) != 0xFFFF) return null // vps_reserved_0xffff_16bits
        skipProfileTierLevel(r, maxSub)
        orderingInfo(rbsp, r, maxSub)
    }.getOrNull()

    /** The sub-layer ordering info at [r] (its present flag first), the same in an SPS and a VPS, and the stop bit. */
    private fun orderingInfo(rbsp: ByteArray, r: H264.BitReader, maxSub: Int): ReorderLayout? {
        val all = r.bits(1) == 1
        val layers = if (all) maxSub + 1 else 1
        val at = IntArray(layers)
        val end = IntArray(layers)
        val value = IntArray(layers)
        val dec = IntArray(layers)
        for (i in 0 until layers) {
            dec[i] = r.ue()
            at[i] = r.pos
            value[i] = r.ue()
            end[i] = r.pos
            r.ue() // max_latency_increase_plus1
        }
        // The stop bit: the last bit set (trailing_zero bytes are not in the NAL).
        val last = rbsp.indexOfLast { it.toInt() != 0 }
        if (last < 0) return null
        val stop = last * 8 + 7 - Integer.numberOfTrailingZeros(rbsp[last].toInt() and 0xFF)
        if (stop < r.pos) return null
        return ReorderLayout(rbsp, at, end, value, dec, stop)
    }

    /** What an SPS states of frame reordering (the highest sub-layer's), for the journal; null when unreadable. */
    data class Reordering(val maxNumReorderPics: Int, val maxDecPicBufferingMinus1: Int)

    fun reordering(sps: ByteArray): Reordering? =
        reorderLayout(sps)?.let { Reordering(it.reorder.last(), it.decPicBufferingMinus1.last()) }

    /** What a VPS states of frame reordering (the highest sub-layer's), for the journal; null when unreadable. */
    fun vpsReordering(vps: ByteArray): Reordering? =
        vpsReorderLayout(vps)?.let { Reordering(it.reorder.last(), it.decPicBufferingMinus1.last()) }

    /**
     * [vps] stating no reordering (`vps_max_num_reorder_pics` 0 for every sub-layer), every other bit kept: with
     * [lowLatencySps], so that a decoder that sizes its output delay from the VPS does not hold pictures back either.
     * `vps_max_dec_pic_buffering_minus1` and `vps_max_latency_increase_plus1` are kept (the buffer the encoder needs is
     * its own). [vps] itself when it already states 0, cannot be read, or would not read back the same.
     */
    fun lowLatencyVps(vps: ByteArray): ByteArray {
        val l = vpsReorderLayout(vps) ?: return vps
        if (l.reorder.all { it == 0 }) return vps
        return withVpsReorder(vps, 0) ?: vps
    }

    /** [vps] with `vps_max_num_reorder_pics` [value] for every sub-layer, every other bit kept; null as [withReorder]. */
    internal fun withVpsReorder(vps: ByteArray, value: Int): ByteArray? {
        val l = vpsReorderLayout(vps) ?: return null
        val (out, shift) = rewriteReorder(vps, l, value)
        val back = vpsReorderLayout(out)
        val same = back != null && back.reorder.all { it == value } &&
            back.decPicBufferingMinus1.contentEquals(l.decPicBufferingMinus1) && back.stopBit == l.stopBit + shift &&
            back.reorderAt[0] == l.reorderAt[0] && back.reorderAt.size == l.reorderAt.size
        return if (same) out else null
    }

    /** [nal] with the reorder field of [l] set to [value] in every sub-layer; and how many bits it moved what follows. */
    private fun rewriteReorder(nal: ByteArray, l: ReorderLayout, value: Int): Pair<ByteArray, Int> {
        val w = H264.BitWriter()
        var from = 0
        var shift = 0
        for (i in l.reorderAt.indices) {
            w.copy(l.rbsp, from, l.reorderAt[i])
            w.ue(value)
            from = l.reorderEnd[i]
            shift += ueBits(value) - (l.reorderEnd[i] - l.reorderAt[i])
        }
        w.copy(l.rbsp, from, l.stopBit)
        w.bits(1, 1) // rbsp_stop_one_bit, then zeros to the byte
        return nal.copyOfRange(0, 2) + H264.escape(w.toByteArray()) to shift
    }

    /**
     * [sps] stating that no picture is ever reordered (`sps_max_num_reorder_pics` 0 for every sub-layer), its other
     * fields kept bit for bit: HEVC's counterpart of [H264.lowLatencySps] (HEVC states it in the SPS itself, not in the
     * VUI). A decoder then outputs each picture as soon as it is decoded instead of holding up to the level's buffer.
     * Only for a stream without B-frames (the encoder's KEY_MAX_B_FRAMES 0). [sps] itself when it already states 0, cannot
     * be read, or the rewritten one would not read back the same.
     */
    fun lowLatencySps(sps: ByteArray): ByteArray {
        val l = reorderLayout(sps) ?: return sps
        if (l.reorder.all { it == 0 }) return sps
        return withReorder(sps, 0) ?: sps
    }

    /**
     * [sps] with `sps_max_num_reorder_pics` [value] for every sub-layer, every other bit kept; null when it cannot be read
     * or the result would not read back the same (its size, level, profile, buffering, and the bits after the field).
     */
    internal fun withReorder(sps: ByteArray, value: Int): ByteArray? {
        val l = reorderLayout(sps) ?: return null
        val (out, shift) = rewriteReorder(sps, l, value)
        val before = parseSps(sps)
        val after = parseSps(out)
        val back = reorderLayout(out)
        val same = before != null && after != null && back != null &&
            before.width == after.width && before.height == after.height && before.levelIdc == after.levelIdc &&
            before.profileIdc == after.profileIdc && before.chromaFormatIdc == after.chromaFormatIdc &&
            before.constraints.contentEquals(after.constraints) && back.reorder.all { it == value } &&
            back.decPicBufferingMinus1.contentEquals(l.decPicBufferingMinus1) && back.stopBit == l.stopBit + shift
        return if (same) out else null
    }

    /** The bits of [v] as ue(v). */
    private fun ueBits(v: Int): Int = 2 * (31 - Integer.numberOfLeadingZeros(v + 1)) + 1

    /**
     * [annexB] with the first SPS before its first slice replaced by [replace] of it (the SPS without start code);
     * [annexB] itself when there is none or [replace] gives it back unchanged.
     */
    fun replaceLeadingSps(annexB: ByteArray, replace: (ByteArray) -> ByteArray): ByteArray = replaceLeading(annexB, NAL_SPS, replace)

    /** As [replaceLeadingSps], for the VPS. */
    fun replaceLeadingVps(annexB: ByteArray, replace: (ByteArray) -> ByteArray): ByteArray = replaceLeading(annexB, NAL_VPS, replace)

    private fun replaceLeading(annexB: ByteArray, nalType: Int, replace: (ByteArray) -> ByteArray): ByteArray {
        H264.forEachNal(annexB) { s, e ->
            when (type(annexB[s])) {
                nalType -> {
                    val old = annexB.copyOfRange(s, e)
                    val new = replace(old)
                    if (new.contentEquals(old)) return annexB
                    return annexB.copyOfRange(0, s) + new + annexB.copyOfRange(e, annexB.size)
                }
                in 0..31 -> return annexB
            }
        }
        return annexB
    }

    /**
     * The general_level_idc (30 × the level) a Main-tier [width] × [height] frame at [fps] needs (H.265 table A.8:
     * MaxLumaPs, MaxLumaSr, and each side at most √(8 × MaxLumaPs)): 1080p30 120 (4.0), 1080p60 123 (4.1), 1440p60 and
     * 2160p30 150 (5.0), 2160p60 153 (5.1).
     */
    fun levelIdc(width: Int, height: Int, fps: Int): Int {
        val ps = width.toLong() * height
        val sr = ps * fps
        val side = maxOf(width, height).toLong()
        for ((idc, maxPs, maxSr) in LEVELS) {
            if (ps <= maxPs && sr <= maxSr && side * side <= 8 * maxPs) return idc
        }
        return LEVELS.last().first
    }

    /** level_idc, MaxLumaPs, MaxLumaSr (H.265 table A.8, Main tier), from level 3.1 up. */
    private val LEVELS = listOf(
        Triple(93, 983_040L, 33_177_600L),
        Triple(120, 2_228_224L, 66_846_720L),
        Triple(123, 2_228_224L, 133_693_440L),
        Triple(150, 8_912_896L, 267_386_880L),
        Triple(153, 8_912_896L, 534_773_760L),
        Triple(156, 8_912_896L, 1_069_547_520L),
        Triple(180, 35_651_584L, 1_069_547_520L),
        Triple(183, 35_651_584L, 2_139_095_040L),
        Triple(186, 35_651_584L, 4_278_190_080L),
    )

    /**
     * The `codecParameter` of a Cast Streaming OFFER's HEVC stream, as Chrome writes it (Main profile, Main tier,
     * progressive): `hev1.1.6.L{level}.B0`. Never `hvc1…`: Open Screen's receiver rejects the whole OFFER for it
     * (offer_messages.cc `CodecParameterIsValid` wants `hev1`).
     */
    fun offerCodecParameter(width: Int, height: Int, fps: Int): String = "hev1.1.6.L${levelIdc(width, height, fps)}.B0"

    /**
     * The `HEVCDecoderConfigurationRecord` (ISO 14496-15 §8.3.3.1.2) of [vps], [sps] and [pps]: profile, tier and level
     * from the SPS, 4-byte NAL lengths, one array per parameter set. Null when the SPS does not parse.
     */
    fun hvcC(vps: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray? {
        val p = parseSps(sps) ?: return null
        if (type(vps) != NAL_VPS || type(pps) != NAL_PPS) return null
        val out = ByteArrayOutputStream()
        out.write(1)
        out.write((p.profileSpace shl 6) or ((if (p.highTier) 1 else 0) shl 5) or p.profileIdc)
        for (k in 3 downTo 0) out.write((p.compatibility ushr (8 * k)) and 0xFF)
        out.write(p.constraints)
        out.write(p.levelIdc)
        out.write(0xF0); out.write(0x00) // reserved, min_spatial_segmentation_idc 0
        out.write(0xFC) // reserved, parallelismType 0 (unknown)
        out.write(0xFC or p.chromaFormatIdc)
        out.write(0xF8 or p.bitDepthLumaMinus8)
        out.write(0xF8 or p.bitDepthChromaMinus8)
        out.write(0); out.write(0) // avgFrameRate unknown
        // constantFrameRate 0, numTemporalLayers, temporalIdNested, lengthSizeMinusOne 3.
        out.write(((p.maxSubLayersMinus1 + 1) shl 3) or ((if (p.temporalIdNesting) 1 else 0) shl 2) or 3)
        out.write(3)
        for ((t, nal) in listOf(NAL_VPS to vps, NAL_SPS to sps, NAL_PPS to pps)) {
            if (nal.size > 0xFFFF) return null
            out.write(0x80 or t) // array_completeness 1
            out.write(0); out.write(1)
            out.write(nal.size ushr 8); out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    /** Size of the ISO `VisualSampleEntry` fields before its boxes. */
    const val VISUAL_SAMPLE_ENTRY = 86

    /**
     * An ISO `hvc1` VisualSampleEntry (ISO 14496-12 §12.1.3) holding the `hvcC` box of [vps], [sps] and [pps]: what
     * an AirPlay codec packet for HEVC carries (UxPlay `raop_rtp_mirror.c` reads `hvc1` at its offset 4 and the VPS
     * array at 0x75). Null when the parameter sets do not parse.
     */
    fun sampleEntry(vps: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray? {
        val p = parseSps(sps) ?: return null
        val record = hvcC(vps, sps, pps) ?: return null
        val out = ByteArray(VISUAL_SAMPLE_ENTRY + 8 + record.size)
        fun u16(off: Int, v: Int) { out[off] = (v ushr 8).toByte(); out[off + 1] = v.toByte() }
        fun u32(off: Int, v: Int) { u16(off, v ushr 16); u16(off + 2, v) }
        u32(0, out.size)
        "hvc1".toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        u16(14, 1) // data_reference_index
        u16(32, p.width)
        u16(34, p.height)
        u32(36, 0x00480000) // 72 dpi
        u32(40, 0x00480000)
        u16(48, 1) // frame_count
        u16(82, 0x0018) // depth
        u16(84, 0xFFFF) // pre_defined -1
        u32(VISUAL_SAMPLE_ENTRY, 8 + record.size)
        "hvcC".toByteArray(Charsets.US_ASCII).copyInto(out, VISUAL_SAMPLE_ENTRY + 4)
        record.copyInto(out, VISUAL_SAMPLE_ENTRY + 8)
        return out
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
