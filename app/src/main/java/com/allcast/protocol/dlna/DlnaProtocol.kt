package com.allcast.protocol.dlna

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.allcast.R
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastJournal
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.valueOrNull
import com.allcast.discovery.Upnp
import com.allcast.discovery.UpnpDescription
import com.allcast.discovery.UpnpDevice
import com.allcast.discovery.UpnpService
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.util.S
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * DLNA / UPnP AV (docs/research/dlna-browser.md §1–2): photos, videos and music on a MediaRenderer, and the screen as
 * a live MPEG-TS a few seconds late. Samsung Tizen TVs, the Freebox Player, LG, Sony, Philips, Kodi…
 *
 * Connecting reads what discovery found (`Upnp.toSighting`'s attributes: the description's location, the AVTransport
 * and RenderingControl control URLs), fetches the description again for the ConnectionManager and the service
 * descriptions (which actions, which seek modes, the volume's range), checks the renderer answers
 * (GetTransportInfo), then asks for its Sink formats (GetProtocolInfo).
 *
 * [socketFactory]: the sockets to the renderer; by default bound to the Wi-Fi network. [clock]: elapsedRealtime.
 */
class DlnaProtocol(
    private val socketFactory: (() -> Socket)? = null,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val timing: DlnaTiming = DlnaTiming(),
    private val screenTitle: () -> String = { S(R.string.dlna_screen_title) },
) : CastProtocol {
    override val protocol: Protocol = Protocol.Dlna
    override val jobs: Set<CastJob> = setOf(CastJob.Media, CastJob.Mirror)

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val sockets = socketFactory ?: wifiSockets(context.android)
        val http = UpnpHttp(sockets)
        val soap = SoapClient(http)
        val a = endpoint.attributes
        var av = a[ATTR_AV_URL]?.let { ServiceRef(it, a[ATTR_AV_TYPE] ?: AV_TRANSPORT_1) }
        var rc = a[ATTR_RC_URL]?.let { ServiceRef(it, a[ATTR_RC_TYPE] ?: RENDERING_CONTROL_1) }
        var cm: ServiceRef? = null
        val description = a[ATTR_LOCATION]?.let { loc -> fetch(http, loc)?.let { Upnp.parseDescription(it, loc) } }
        description?.let { pick(it, a[ATTR_UDN], av?.controlUrl) }?.let { d ->
            d.avTransport?.ref()?.let { av = it }
            d.renderingControl?.ref()?.let { rc = it }
            cm = d.service("ConnectionManager")?.ref()
        }
        val avRef = av ?: return CastResult.Err(
            if (description == null) CastError.Unreachable("no description") else CastError.NotSupported("no AVTransport"),
        )
        val renderer = Renderer(soap, avRef, rc, cm)
        // The renderer answers at all (off, asleep, another network: no connection).
        val transport = renderer.transportInfo()
        if (transport is CastResult.Err && transport.error.retryable) return transport
        val (sinkResult, avInfo, rcInfo) = coroutineScope {
            val sink = async { renderer.sinkProtocols() }
            val avInfo = async { scpd(http, avRef.scpdUrl) }
            val rcInfo = async { scpd(http, rc?.scpdUrl) }
            Triple(sink.await(), avInfo.await(), rcInfo.await())
        }
        val sink = sinkResult.valueOrNull()
        sinkJournal(sinkResult).forEach { context.journal(CastJournal.Step.Connect, CastJournal.Outcome.Ok, it) }
        context.progress(ConnectStep.Secured)
        if (context.job == CastJob.Mirror && sink != null && sink.firstAccepted(DlnaConnection.LIVE_MIMES) == null) {
            return CastResult.Err(CastError.MediaNotSupported("no MPEG-TS in the renderer's Sink"))
        }
        val lease = when (val r = context.http()) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        return CastResult.Ok(
            DlnaConnection(
                renderer, avInfo, rcInfo, sink, lease, context.scope,
                if (context.job == CastJob.Mirror) screenTitle() else "", clock, timing,
                DlnaLog { step, outcome, detail -> context.journal(step, outcome, detail) },
            ),
        )
    }

    private suspend fun fetch(http: UpnpHttp, url: String): String? = withContext(Dispatchers.IO) {
        runCatching { http.get(url) }.getOrNull()?.takeIf { it.status in 200..299 }?.text
    }

    private suspend fun scpd(http: UpnpHttp, url: String?): ServiceInfo =
        url?.let { fetch(http, it) }?.let(ServiceInfo::parse) ?: ServiceInfo.Unknown

    private fun UpnpService.ref(): ServiceRef? = controlUrl?.let { ServiceRef(it, serviceType, scpdUrl) }

    companion object {
        const val AV_TRANSPORT_1 = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RENDERING_CONTROL_1 = "urn:schemas-upnp-org:service:RenderingControl:1"

        // What discovery puts in the endpoint (discovery/Upnp.kt toSighting).
        const val ATTR_LOCATION = "location"
        const val ATTR_UDN = "udn"
        const val ATTR_AV_URL = "avTransportControlUrl"
        const val ATTR_AV_TYPE = "avTransportType"
        const val ATTR_RC_URL = "renderingControlUrl"
        const val ATTR_RC_TYPE = "renderingControlType"

        /**
         * For the technical journal, once per connection: the renderer's whole Sink list (which transports, `http-get`,
         * `rtsp-rtp-udp`…, and which containers it says it takes), and the DLNA fields Allcast sends it. Several lines,
         * each within [CastJournal.MAX_DETAIL]: the counts, what Allcast sends (live, then files and photos), then the Sink entries in numbered pieces
         * (a GStreamer renderer lists dozens; one line would be cut inside the list).
         */
        fun sinkJournal(sink: CastResult<SinkProtocols>): List<String> {
            val sends = listOf(
                "Allcast sends, live screen: ${DlnaFeatures.LIVE} with " +
                    DlnaConnection.LIVE_HEADERS.entries.joinToString(", ") { "${it.key}: ${it.value}" },
                "Allcast sends, files: ${DlnaFeatures.forFile("video/mp4", com.allcast.model.MediaType.Video)}; " +
                    "photos: ${DlnaFeatures.forFile("image/jpeg", com.allcast.model.MediaType.Photo)}",
            )
            val e = when (sink) {
                is CastResult.Ok -> sink.value.entries
                is CastResult.Err -> return listOf(
                    "no Sink: GetProtocolInfo failed (${sink.error.detail ?: sink.error::class.simpleName})",
                ) + sends
            }
            val pieces = chunks(e.map { "${it.protocol}:${it.network}:${it.contentFormat}:${it.additionalInfo}" }, CastJournal.MAX_DETAIL - 16)
            val head = buildString {
                append("renderer's Sink (GetProtocolInfo), ").append(e.size).append(" entries")
                if (e.isNotEmpty()) {
                    append(" (")
                    append(e.groupingBy { it.protocol.lowercase(java.util.Locale.ROOT) }.eachCount().entries.joinToString(", ") { "${it.key} ×${it.value}" })
                    append("), in ").append(pieces.size).append(if (pieces.size == 1) " line" else " lines")
                }
            }
            return listOf(head) + sends + pieces.mapIndexed { i, p -> "Sink ${i + 1}/${pieces.size}: $p" }
        }

        /** [items] joined by commas, in pieces of at most [max] characters, cut between items (one too long is cut). */
        private fun chunks(items: List<String>, max: Int): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            for (raw in items) {
                val item = raw.take(max)
                if (cur.isNotEmpty() && cur.length + 1 + item.length > max) { out += cur.toString(); cur.clear() }
                if (cur.isNotEmpty()) cur.append(',')
                cur.append(item)
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }

        /** The renderer discovery saw: same UDN, else same AVTransport control URL, else the first renderer. */
        fun pick(d: UpnpDescription, udn: String?, avUrl: String?): UpnpDevice? {
            val renderers = d.renderers
            return renderers.firstOrNull { udn != null && it.udn.equals(udn, ignoreCase = true) }
                ?: renderers.firstOrNull { avUrl != null && it.avTransport?.controlUrl == avUrl }
                ?: renderers.firstOrNull()
        }

        /** Sockets that leave by the Wi-Fi (or Ethernet) network, whatever the default network is. */
        fun wifiSockets(context: Context): () -> Socket {
            val network = runCatching {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                cm?.allNetworks?.firstOrNull { n ->
                    val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                }
            }.getOrNull() ?: return { Socket() }
            return { runCatching { network.socketFactory.createSocket() }.getOrElse { Socket() } }
        }
    }
}
