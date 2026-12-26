package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import com.allcast.model.QualityReach
import com.allcast.model.ReachLimit
import com.allcast.model.VideoCodec
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Where the phone's picture sits in the encoded frame (the rest is black: pillar or letter boxes). */
data class ContentRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** What the video encoder is set to. */
data class EncoderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    /** bit/s */
    val bitrate: Int,
    val keyFrameIntervalS: Int,
    /** The phone's picture inside the frame. */
    val content: ContentRect,
    /** The encoder drops frames beyond [fps] (KEY_MAX_FPS_TO_ENCODER): set when the phone's heat lowers the rate. */
    val capFps: Boolean = false,
) {
    /** The frame's lines (its short side). */
    val lines: Int get() = minOf(width, height)

    /** The same, smaller (the encoder refused the size): [factor] of each side, aligned. */
    fun scaled(factor: Double, screenWidth: Int, screenHeight: Int): EncoderConfig {
        val w = align(width * factor, 16)
        val h = align(height * factor, 8)
        return copy(width = w, height = h, bitrate = (bitrate * factor * factor).roundToInt().coerceAtLeast(QualityPolicy.MIN_BITRATE),
            content = QualityPolicy.fit(screenWidth, screenHeight, w, h))
    }
}

internal fun align(v: Double, to: Int): Int = ((v / to).roundToInt() * to).coerceAtLeast(to)

/** What the phone's H.264 (or HEVC) encoder takes (capture/VideoEncoder.kt reads it from MediaCodecInfo). */
fun interface EncoderCaps {
    fun supports(width: Int, height: Int, fps: Int): Boolean

    companion object {
        /** No limit known: the encoder's own refusal, at configure time, is the only check. */
        val Any = EncoderCaps { _, _, _ -> true }
    }
}

/**
 * The encoder's settings from the Qualité setting, the receiver's limits ([StreamRequest]), the screen and the encoder:
 * - « Fluide » ([Quality.Smooth]): 720 lines at 60 fps when the receiver allows it (else the receiver's rate, 30 on
 *   most), for motion.
 * - « Haute qualité » ([Quality.High]): up to the « Résolution maximale » setting (and the receiver), 30 fps, more bits.
 * - « Auto »: adaptive. It climbs a ladder of rungs ([autoLadder]: the lines first, 720p30, 1080p30, 1440p30, 2160p30,
 *   then the frame rate, 60 fps at the top when the receiver takes it), as far as the phone, the screen, the receiver and the
 *   « Résolution maximale » setting allow, starting at 1080p30; [AutoQuality] moves it up while the link stays healthy
 *   and down when the latency grows ([config]'s `autoRung`). Without a rung (a path that does not adapt, as AirPlay's
 *   HLS stream), 1080 lines (or less if the setting or the receiver says so) at 30 fps. The protocol may lower the
 *   bitrate as the Wi-Fi allows (MirrorSource.setBitrateShare), in every quality.
 * - « Max » ([Quality.Max], [max]): the most lines and frames per second the encoder, the screen and the receiver allow
 *   together, up to [MAX_LINES] at [MAX_FPS], whatever « Résolution maximale » says.
 * Above 1080 lines, a frame is never taller than the screen's long side (the portrait picture's height in a landscape
 * frame): more lines would only upscale. The encoder's limits ([EncoderCaps]) and the receiver's pixel rate
 * ([StreamRequest.maxPixelsPerSecond]) come last: the rate drops to 30 first (but for « Fluide », which keeps its rate
 * and loses lines), then the lines, by steps (1440, 1080, 720, 540).
 * Landscape canvas: a 16:9 frame with the phone's picture fitted inside (a portrait phone is pillar-boxed); native
 * canvas: the phone's own aspect. Sides are aligned (width to 16, height to 8) as hardware encoders want.
 *
 * [heat] (ThermalGovernor's step) lightens it for a hot phone: 1 halves the frame rate (15 fps at least, enforced by
 * the encoder), 2 also takes a third of the lines off. « Max » above 1080 lines at more than 30 fps first loses a rung
 * of lines instead (2160p60 to 1440p60), its rate kept; its next step is the first one of the others. The bitrate
 * follows from the smaller figures.
 */
object QualityPolicy {
    const val MIN_BITRATE = 1_000_000
    const val HD_LINES = 1080
    const val SMOOTH_FPS = 60
    const val BASE_FPS = 30
    /** The most « Max » sends: 4K lines, 60 frames per second (what receivers' panels show; AirPlay's own maximum). */
    const val MAX_LINES = 2160
    const val MAX_FPS = 60
    /**
     * HEVC's share of H.264's bits per pixel for the same picture (a guess for low-latency hardware HEVC on screen
     * content, to be checked by eye and with the journal's measured kbit/s).
     */
    const val HEVC_BPP_FACTOR = 0.75
    /**
     * A still photo's bits per second for each pixel of its frame (10.4 Mbit/s at 1080 lines): fine detail everywhere,
     * that a phone's screen seldom has, and only the first pictures of it take them. HEVC gets as many as H.264.
     */
    const val STILL_BITS_PER_PIXEL = 5
    /** The larger frames a still photo may get ([photoConfig]), from the most down. */
    private val PHOTO_STEPS = intArrayOf(MAX_LINES, 1440)
    /**
     * The fewest bits per second for each pixel of a photo's larger frame (16.6 Mbit/s at 2160 lines): with less, its
     * first pictures would be coarser on the TV than the smaller frame's.
     */
    private const val PHOTO_MIN_BITS_PER_PIXEL = 2
    /** The lowest frame rate the heat steps down to. */
    const val HEAT_MIN_FPS = 15
    private val STEPS = intArrayOf(1440, 1080, 720, 540)

    fun config(
        screenWidth: Int,
        screenHeight: Int,
        request: StreamRequest,
        quality: Quality,
        maxLines: Int,
        caps: EncoderCaps = EncoderCaps.Any,
        heat: Int = 0,
        /** « Auto »'s rung now ([autoLadder], [AutoQuality]); null: « Auto » at its fixed 1080p30. */
        autoRung: Rung? = null,
    ): EncoderConfig {
        if (quality == Quality.Auto && autoRung != null) {
            return finish(screenWidth, screenHeight, request, autoRung.lines, autoRung.fps, autoBpp(autoRung.fps), heat)
        }
        val (qualityLines, qualityFps, bitsPerPixel) = when (quality) {
            Quality.Smooth -> Triple(720, SMOOTH_FPS, 0.08)
            Quality.High -> Triple(maxLines, BASE_FPS, 0.16)
            Quality.Auto -> Triple(HD_LINES, BASE_FPS, 0.10)
            Quality.Max -> {
                val (top, f) = max(screenWidth, screenHeight, request, caps)
                var l = top
                var left = heat
                // Hot, above 1080 lines at more than 30 fps: the first step takes a rung of lines off and keeps the rate
                // (what « Max » was chosen for; 4K30 would still be the heaviest 30 fps mode); the next steps as usual.
                // The lines the frame really has (a smaller receiver bounds them below the ladder's rung).
                val real = frame(screenWidth, screenHeight, request, l).let { (w, h) -> minOf(w, h) }
                if (left >= 1 && heatDropsLines(real, f)) { l = STEPS.first { it < real }; left-- }
                return finish(screenWidth, screenHeight, request, l, f, if (f > BASE_FPS) MAX_BPP_FAST else MAX_BPP, left)
            }
        }
        var lines = minOf(qualityLines, maxLines, usefulLines(screenWidth, screenHeight))
        var fps = minOf(qualityFps, request.maxFps).coerceAtLeast(1)
        fun fits(l: Int, f: Int) = fits(screenWidth, screenHeight, request, caps, l, f)
        fun smaller(l: Int) = STEPS.filter { it < l }
        if (fps > BASE_FPS && !fits(lines, fps)) {
            // « Fluide » keeps its rate with fewer lines (down to 540); else, and the others at once, 30 fps.
            val kept = if (quality == Quality.Smooth) smaller(lines).firstOrNull { fits(it, fps) } else null
            if (kept != null) lines = kept else fps = BASE_FPS
        }
        // Then the lines, by steps; when none fits, the encoder's own refusal decides (VideoEncoder.create scales down).
        if (!fits(lines, fps)) lines = smaller(lines).firstOrNull { fits(it, fps) } ?: lines
        return finish(screenWidth, screenHeight, request, lines, fps, bitsPerPixel, heat)
    }

    /**
     * « Max »: the lines and rate (before the heat) for [request], from the most down. The top is [MAX_LINES], or the
     * screen's long side when it is shorter (no upscale), or 1080 when the encoder's limits are not known (as the 4K
     * setting, which needs them); the rate is the receiver's, at most [MAX_FPS]. When the encoder or the receiver's
     * pixel rate cannot take both at their most:
     * 1. the rate is kept and the lines go down, but not below 1080: 2160p60, 1440p60, 1080p60 (judder shows on a
     *    phone's moving picture far more than 1440 lines against 2160; 1440p60 fits under a 4K30 performance point);
     * 2. else 30 fps at the most lines that fit: 2160p30, 1440p30, 1080p30, then 720p30, 540p30 (below 1080p60, the
     *    lines count more on a TV; 720p60 is « Fluide »'s own);
     * 3. else the top at 30, the encoder's own refusal deciding (VideoEncoder.create scales down).
     */
    private fun max(sw: Int, sh: Int, request: StreamRequest, caps: EncoderCaps): Pair<Int, Int> {
        val top = minOf(if (caps === EncoderCaps.Any) HD_LINES else MAX_LINES, usefulLines(sw, sh))
        val ladder = listOf(top) + STEPS.filter { it < top }
        val hi = minOf(MAX_FPS, request.maxFps).coerceAtLeast(1)
        val lo = minOf(BASE_FPS, hi)
        fun fits(l: Int, f: Int) = fits(sw, sh, request, caps, l, f)
        if (hi > BASE_FPS) ladder.firstOrNull { it >= HD_LINES && fits(it, hi) }?.let { return it to hi }
        return (ladder.firstOrNull { fits(it, lo) } ?: top) to lo
    }

    /** One step of « Auto »'s ladder: the frame's lines (its short side, as the receiver gets it) and its rate. */
    data class Rung(val lines: Int, val fps: Int) {
        override fun toString() = "${lines}p$fps"
    }

    /**
     * « Auto »'s ladder for [request], from the lightest rung up: what [AutoQuality] climbs while the link allows it.
     * The top is « Max »'s own choice ([max]: the encoder, the screen, the receiver) with its lines capped by the
     * « Résolution maximale » setting ([maxLines]: the user's own cap, which « Max » alone ignores). The lines first,
     * then the frame rate (as the owner put it: more quality, then more frames a second on top of it):
     * - 720p30, 1080p30, 1440p30, 2160p30, up to the top's lines;
     * - then the top's lines at its rate (60 fps when the receiver, the encoder and the screen allow it).
     * Stepping down from the top, its first step is the same frame paced to 30 fps ([AutoQuality]), then fewer lines.
     * Every rung fits the encoder and the receiver's pixel rate, and rungs that make the same frame (a receiver smaller
     * than the rung) are one. Its lines are the frame's real ones, so that [config] makes that frame again.
     */
    fun autoLadder(screenWidth: Int, screenHeight: Int, request: StreamRequest, maxLines: Int, caps: EncoderCaps = EncoderCaps.Any): List<Rung> {
        val (maxL, topFps) = max(screenWidth, screenHeight, request, caps)
        val topLines = minOf(maxL, maxLines, usefulLines(screenWidth, screenHeight))
        val slow = minOf(BASE_FPS, topFps)
        val wanted = ArrayList<Rung>()
        for (l in intArrayOf(720, HD_LINES)) wanted += Rung(minOf(l, topLines), slow)
        for (l in intArrayOf(1440, MAX_LINES)) if (l <= topLines) wanted += Rung(l, slow)
        wanted += Rung(topLines, slow)
        wanted += Rung(topLines, topFps)
        val out = ArrayList<Rung>()
        for (r in wanted) {
            if (!fits(screenWidth, screenHeight, request, caps, r.lines, r.fps)) continue
            val real = frame(screenWidth, screenHeight, request, r.lines).let { (w, h) -> Rung(minOf(w, h), r.fps) }
            val last = out.lastOrNull()
            // Only rungs that weigh more than the last one (more lines, or the same lines faster).
            if (last == null || (real.lines >= last.lines && real.fps >= last.fps && real != last)) out += real
        }
        if (out.isEmpty()) {
            // Nothing fits on paper: « Auto »'s fixed rung, the encoder's own refusal deciding (VideoEncoder.create).
            val l = minOf(HD_LINES, topLines)
            out += frame(screenWidth, screenHeight, request, l).let { (w, h) -> Rung(minOf(w, h), slow) }
        }
        return out
    }

    /** Where « Auto » starts on [ladder]: the most it can make up to 1080p30 (« Auto »'s fixed rung before it adapted). */
    fun autoStart(ladder: List<Rung>): Int =
        ladder.indexOfLast { it.lines <= HD_LINES && it.fps <= BASE_FPS }.coerceAtLeast(0)

    /** « Auto »'s bits per pixel: as before it adapted at 30 fps; less at 60, where consecutive frames differ less. */
    private fun autoBpp(fps: Int): Double = if (fps > BASE_FPS) AUTO_BPP_FAST else AUTO_BPP

    /**
     * Whether « Max » at [lines] and [fps] meets the phone's first heat step with fewer lines (2160 to 1440, 1440 to
     * 1080), its rate kept, rather than with half the rate (the session page says so).
     */
    fun heatDropsLines(lines: Int, fps: Int): Boolean = lines > HD_LINES && fps > BASE_FPS

    /** The encoder takes the frame for [lines] at [fps], within the receiver's pixel rate. */
    private fun fits(sw: Int, sh: Int, request: StreamRequest, caps: EncoderCaps, lines: Int, fps: Int): Boolean =
        frame(sw, sh, request, lines).let { (w, h) -> caps.supports(w, h, fps) && withinPixelRate(request, w, h, fps) }

    private fun withinPixelRate(request: StreamRequest, w: Int, h: Int, fps: Int) =
        request.maxPixelsPerSecond?.let { w.toDouble() * h * fps <= it } ?: true

    /** The frame for [lines] at [fps], lightened for the [heat], with its bitrate: what every mode ends with. */
    private fun finish(sw: Int, sh: Int, request: StreamRequest, lines: Int, negotiatedFps: Int, bitsPerPixel: Double, heat: Int): EncoderConfig {
        var fps = negotiatedFps
        var size = frame(sw, sh, request, lines)
        // Nothing on the ladder within the receiver's pixel rate (a receiver that states less than 540p30): the frame
        // shrinks to it, as Open Screen's sender does.
        if (!withinPixelRate(request, size.first, size.second, fps)) {
            val k = sqrt(request.maxPixelsPerSecond!! / (size.first.toDouble() * size.second * fps))
            size = ((size.first * k).toInt() / 16 * 16).coerceAtLeast(16) to ((size.second * k).toInt() / 8 * 8).coerceAtLeast(8)
        }
        // The heat steps lighten what was negotiated (quality, ceiling, receiver, encoder), never replace it: the rate
        // is halved from the negotiated one, and a third of the lines the frame really has (its short side) goes.
        if (heat >= 1) fps = minOf(fps, maxOf(HEAT_MIN_FPS, fps / 2))
        if (heat >= 2) size = frame(sw, sh, request, minOf(size.first, size.second) * 2 / 3)
        val (w, h) = size
        // HEVC carries the same picture in fewer bits: below the receiver's cap, a quarter fewer (screen content at low
        // latency gains less than film's 30 to 50 %); at the cap (« Max » above 1080 lines), the gain is picture quality.
        val bpp = if (request.videoCodec == VideoCodec.Hevc) bitsPerPixel * HEVC_BPP_FACTOR else bitsPerPixel
        val bitrate = (w.toDouble() * h * fps * bpp).roundToInt().coerceIn(MIN_BITRATE, maxOf(MIN_BITRATE, request.maxBitrate))
        return EncoderConfig(w, h, fps, bitrate, request.keyFrameIntervalS.coerceAtLeast(1), fit(sw, sh, w, h), capFps = heat >= 1)
    }

    /**
     * What « Max » gets for [request] (before the heat) and what bounds it ([QualityReach.by]): Allcast's own top
     * ([MAX_LINES] at [MAX_FPS]), the phone (its encoder, its screen: what it would make for a receiver that took
     * anything), the TV (what it stated), or both.
     */
    fun reach(screenWidth: Int, screenHeight: Int, request: StreamRequest, caps: EncoderCaps = EncoderCaps.Any): QualityReach {
        fun mode(r: StreamRequest, c: EncoderCaps) = config(screenWidth, screenHeight, r, Quality.Max, HD_LINES, c).let { VideoMode(it.width, it.height, it.fps) }
        val got = mode(request, caps)
        val open = StreamRequest(maxWidth = 7680, maxHeight = 4320, maxFps = MAX_FPS, canvas = request.canvas)
        val phone = mode(open, caps)
        // The TV's alone: an encoder that takes anything (not [EncoderCaps.Any], which stops at 1080 lines).
        val tv = mode(request, EncoderCaps { _, _, _ -> true })
        val by = when {
            got.lines >= MAX_LINES && got.fps >= MAX_FPS -> ReachLimit.Top
            got == phone -> ReachLimit.Phone
            got == tv -> ReachLimit.Tv
            else -> ReachLimit.Both
        }
        return QualityReach(got.lines, got.fps, by)
    }

    /**
     * [reach], with what the protocol [offered] the receiver (null: not known). When that offer was made for another
     * quality (« Max » chosen during the session) and the receiver took all of it, the limit is the offer, not the TV:
     * a new cast in « Max » would get more ([ReachLimit.Offer]).
     */
    fun reach(screenWidth: Int, screenHeight: Int, request: StreamRequest, caps: EncoderCaps, offered: VideoMode?, maxLines: Int): QualityReach {
        val r = reach(screenWidth, screenHeight, request, caps)
        if (offered == null || (r.by != ReachLimit.Tv && r.by != ReachLimit.Both)) return r
        // The receiver stated less than was offered: that is its own limit.
        if (request.maxHeight < offered.height || request.maxFps < offered.fps) return r
        val top = ceiling(screenWidth, screenHeight, maxLines, caps, withMax = true)
        val more = reach(screenWidth, screenHeight, request.copy(maxWidth = top.width, maxHeight = top.height, maxFps = top.fps), caps)
        return if (more.lines > r.lines || more.fps > r.fps) r.copy(by = ReachLimit.Offer) else r
    }

    /** The bitrate for a still photo in [c]'s frame: never below the quality's own, nor above the [receiver]'s maximum. */
    fun stillBitrate(c: EncoderConfig, receiver: Int?): Int =
        maxOf(c.bitrate, minOf(c.width * c.height * STILL_BITS_PER_PIXEL, receiver ?: Int.MAX_VALUE))

    /**
     * The larger frame a still photo of [photoWidth] × [photoHeight] gets on a live path, null when the quality's own
     * ([config]) is the one: a photo stands still, so that the lines a video could not have (its decoder, the heat, the
     * link) cost it nothing but its first two seconds. In « Auto », « Haute qualité » and « Max », up to [MAX_LINES] at
     * [BASE_FPS], as far as the receiver ([StreamRequest.photo] beyond the stream's own limits), the encoder and the
     * photo's own pixels go; « Résolution maximale » at 1080 lines, the default, does not bound it.
     *
     * Not in « Fluide », nor with « Résolution maximale » at 720 (both chosen for a weak link; « Max » ignores the
     * setting), nor on a hot phone, nor on a path that does not adapt (a delayed stream is cut on its key frames, each a
     * photo's whole weight), nor when the encoder's limits are not known, nor with too few bits for it.
     *
     * A frame is worth it with a quarter more lines than the smaller one, for a photo that fills most of them: a new
     * encoder for less would not show. [atLeast]: the lines of the larger frame that runs already: it stays for the next
     * photos, smaller ones included, so that going through the gallery does not start an encoder for each.
     */
    fun photoConfig(
        screenWidth: Int,
        screenHeight: Int,
        request: StreamRequest,
        quality: Quality,
        maxLines: Int,
        caps: EncoderCaps,
        heat: Int,
        photoWidth: Int,
        photoHeight: Int,
        atLeast: Int = 0,
    ): EncoderConfig? {
        if (!request.adaptive || quality == Quality.Smooth || heat > 0 || caps === EncoderCaps.Any) return null
        if (maxLines < HD_LINES && quality != Quality.Max) return null
        val own = config(screenWidth, screenHeight, request, quality, maxLines, caps).lines
        val r = request.photo?.let { request.copy(maxWidth = it.maxWidth, maxHeight = it.maxHeight, maxBitrate = it.maxBitrate) } ?: request
        val fps = minOf(BASE_FPS, r.maxFps).coerceAtLeast(1)
        // The lines of the 16:9 frame in which the photo shows pixel for pixel: more would only enlarge it.
        val full = maxOf(photoHeight, (photoWidth * 9.0 / 16).roundToInt())
        for (step in PHOTO_STEPS) {
            val (w, h) = frame(screenWidth, screenHeight, r, step)
            val lines = minOf(w, h)
            if (lines * 4 < own * 5) continue
            if (lines > atLeast && (full * 4 < own * 5 || full * 6 < lines * 5)) continue
            if (w.toLong() * h * PHOTO_MIN_BITS_PER_PIXEL > r.maxBitrate || !fits(screenWidth, screenHeight, r, caps, step, fps)) continue
            return finish(screenWidth, screenHeight, r, step, fps, 0.0, 0).let { it.copy(bitrate = stillBitrate(it, r.maxBitrate)) }
        }
        return null
    }

    /**
     * What a photo's larger frame may reach with this encoder, whatever the quality becomes, for a receiver that takes
     * anything (MirrorSource.photoCeiling); null when it is not beyond [own], what the stream reaches anyway ([ceiling],
     * [withMax] as there).
     */
    fun photoCeiling(screenWidth: Int, screenHeight: Int, maxLines: Int, caps: EncoderCaps, own: VideoMode, withMax: Boolean = false): VideoMode? {
        val open = StreamRequest(maxWidth = 7680, maxHeight = 4320, maxFps = MAX_FPS)
        val c = photoConfig(screenWidth, screenHeight, open, if (withMax) Quality.Max else Quality.Auto, maxLines, caps, 0, open.maxWidth, open.maxHeight) ?: return null
        return VideoMode(c.width, c.height, c.fps).takeIf { it.lines > own.lines }
    }

    /**
     * The bitrate the encoder gets when congestion control allows [share] of the running quality's own ([quality], its
     * EncoderConfig's; MirrorSource.setBitrateShare): never above it nor the receiver's maximum ([receiver]), never
     * below [MIN_BITRATE]. A share, not a figure: it holds across a quality or heat change (a new encoder gets the same
     * share of its own bitrate), and a calm link raises it back to the quality's own, never past it (more bits than the
     * quality wants would only cost Wi-Fi airtime, so latency).
     */
    fun sharedBitrate(share: Double, quality: Int, receiver: Int?): Int =
        (quality * share.coerceIn(0.0, 1.0)).roundToInt().coerceIn(MIN_BITRATE, maxOf(MIN_BITRATE, minOf(quality, receiver ?: Int.MAX_VALUE)))

    /**
     * The landscape frame and rate the capture could reach for a receiver with no limit, whatever the quality among
     * « Auto » (the top of its ladder), « Fluide » and « Haute qualité » becomes: what a protocol offers ([com.allcast.cast.MirrorSource.ceiling]).
     * « Max » is in it only [withMax] (the quality at the start is « Max »): its 4K60 at 20 Mbit/s is offered to no
     * receiver that was not asked for it. A switch to « Max » later in the session gets what was offered then.
     */
    fun ceiling(screenWidth: Int, screenHeight: Int, maxLines: Int, caps: EncoderCaps = EncoderCaps.Any, withMax: Boolean = false): VideoMode {
        val open = StreamRequest(maxWidth = 7680, maxHeight = 4320, maxFps = MAX_FPS)
        // « Auto » counts with the top of its ladder: what it may climb to during the session.
        val autoTop = autoLadder(screenWidth, screenHeight, open, maxLines, caps).last()
        val modes = Quality.entries.filter { withMax || it != Quality.Max }
            .map { config(screenWidth, screenHeight, open, it, maxLines, caps, autoRung = autoTop.takeIf { _ -> it == Quality.Auto }) }
        val biggest = modes.maxBy { it.height }
        return VideoMode(biggest.width, biggest.height, modes.maxOf { it.fps })
    }

    /** The most lines worth sending: 1080, or the screen's long side when it is longer (never an upscale above 1080). */
    fun usefulLines(screenWidth: Int, screenHeight: Int): Int = maxOf(HD_LINES, maxOf(screenWidth, screenHeight))

    /** 4K (3840 × 2160 at 30 fps) can be made: the encoder takes it and the screen has the lines for it. */
    fun canMake4k(screenWidth: Int, screenHeight: Int, caps: EncoderCaps): Boolean =
        usefulLines(screenWidth, screenHeight) >= 2160 && caps.supports(3840, 2160, BASE_FPS)

    /** « Max »'s bits per pixel: as « Haute qualité » at 30 fps; less at 60, where consecutive frames differ less. */
    private const val MAX_BPP = 0.16
    private const val MAX_BPP_FAST = 0.10
    private const val AUTO_BPP = 0.10
    private const val AUTO_BPP_FAST = 0.07

    private fun frame(screenWidth: Int, screenHeight: Int, request: StreamRequest, lines: Int): Pair<Int, Int> =
        when (request.canvas) {
            Canvas.Landscape -> {
                var hh = minOf(lines, request.maxHeight)
                var ww = hh * 16.0 / 9
                if (ww > request.maxWidth) { ww = request.maxWidth.toDouble(); hh = (ww * 9 / 16).roundToInt() }
                align(ww, 16) to align(hh.toDouble(), 8)
            }
            Canvas.Native -> {
                val short = minOf(screenWidth, screenHeight).toDouble()
                val long = maxOf(screenWidth, screenHeight).toDouble()
                val maxLong = maxOf(request.maxWidth, request.maxHeight).toDouble()
                val maxShort = minOf(request.maxWidth, request.maxHeight).toDouble()
                val scale = minOf(1.0, lines / short, maxShort / short, maxLong / long)
                val sw = screenWidth * scale
                val sh = screenHeight * scale
                align(sw, 16) to align(sh, 8)
            }
        }

    /** The screen's picture fitted (aspect kept, centred) in a [frameWidth] × [frameHeight] frame. */
    fun fit(screenWidth: Int, screenHeight: Int, frameWidth: Int, frameHeight: Int): ContentRect {
        val scale = minOf(frameWidth.toDouble() / screenWidth, frameHeight.toDouble() / screenHeight)
        // Even sizes, so that the picture's edges fall on whole chroma samples.
        val w = ((screenWidth * scale / 2).roundToInt() * 2).coerceAtMost(frameWidth)
        val h = ((screenHeight * scale / 2).roundToInt() * 2).coerceAtMost(frameHeight)
        return ContentRect((frameWidth - w) / 2, (frameHeight - h) / 2, w, h)
    }
}
