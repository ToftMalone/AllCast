package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import java.net.URI
import java.util.Locale

data class UpnpService(
    val serviceType: String,
    val serviceId: String?,
    /** Absolute URLs, resolved against `URLBase` or the description's location. */
    val controlUrl: String?,
    val eventSubUrl: String?,
    val scpdUrl: String?,
)

data class UpnpDevice(
    val deviceType: String,
    val friendlyName: String?,
    val manufacturer: String?,
    val modelName: String?,
    val modelNumber: String?,
    /** `uuid:…`. */
    val udn: String?,
    val services: List<UpnpService>,
    /** Embedded devices (`deviceList`). */
    val children: List<UpnpDevice>,
    /** Samsung's `sec:ProductCap`, comma-separated (`Y2023,…,ScreenMirroringP2PMAC=be:45:…`). */
    val productCap: String? = null,
) {
    /** The Wi-Fi Direct address Samsung renderers publish in [productCap], normalised. */
    val p2pMac: String?
        get() = productCap?.split(',')?.firstOrNull { it.trim().startsWith("ScreenMirroringP2PMAC=", ignoreCase = true) }
            ?.substringAfter('=')?.let(Macs::normalize)

    val isMediaRenderer: Boolean get() = ":device:MediaRenderer:" in deviceType

    fun service(kind: String): UpnpService? = services.firstOrNull { ":service:$kind:" in it.serviceType }

    val avTransport: UpnpService? get() = service("AVTransport")
    val renderingControl: UpnpService? get() = service("RenderingControl")

    fun all(): List<UpnpDevice> = listOf(this) + children.flatMap { it.all() }
}

/** A UPnP device description (UDA 1.1 §2.3): the root device and those it embeds. */
data class UpnpDescription(val location: String, val root: UpnpDevice) {
    /** The MediaRenderers it describes (root or embedded) that have an AVTransport to control. */
    val renderers: List<UpnpDevice> get() = root.all().filter { it.isMediaRenderer && it.avTransport?.controlUrl != null }

    /** Address of the device: the host of its location. */
    val host: String get() = runCatching { URI(location).host }.getOrNull()?.removePrefix("[")?.removeSuffix("]") ?: ""
}

/** AVTransport's `CurrentTransportState` (AVTransport:1 §2.2.1). */
enum class TransportState {
    Stopped, Playing, Transitioning, PausedPlayback, PausedRecording, Recording, NoMediaPresent, Other;

    /** STOPPED and NO_MEDIA_PRESENT: no other controller uses the renderer. */
    val activity: Activity
        get() = when (this) {
            Stopped, NoMediaPresent -> Activity.Idle
            Other -> Activity.Unknown
            else -> Activity.Busy
        }

    companion object {
        fun of(s: String?): TransportState? = when (s?.trim()?.uppercase(Locale.ROOT)) {
            null, "" -> null
            "STOPPED" -> Stopped
            "PLAYING" -> Playing
            "TRANSITIONING" -> Transitioning
            "PAUSED_PLAYBACK" -> PausedPlayback
            "PAUSED_RECORDING" -> PausedRecording
            "RECORDING" -> Recording
            "NO_MEDIA_PRESENT" -> NoMediaPresent
            else -> Other
        }
    }
}

object Upnp {
    const val AV_TRANSPORT_1 = "urn:schemas-upnp-org:service:AVTransport:1"

    /** Reads a description fetched from [location]; null when it is not one. */
    fun parseDescription(xml: String, location: String): UpnpDescription? {
        val root = MiniXml.parse(xml) ?: return null
        if (root.name != "root") return null
        val base = root.childText("URLBase") ?: location
        val device = root.child("device")?.let { device(it, base, 0) } ?: return null
        return UpnpDescription(location, device)
    }

    private fun device(e: XmlElement, base: String, depth: Int): UpnpDevice = UpnpDevice(
        deviceType = e.childText("deviceType") ?: "",
        friendlyName = e.childText("friendlyName"),
        manufacturer = e.childText("manufacturer"),
        modelName = e.childText("modelName"),
        modelNumber = e.childText("modelNumber"),
        udn = e.childText("UDN"),
        services = e.child("serviceList")?.childrenNamed("service").orEmpty().mapNotNull { s ->
            val type = s.childText("serviceType") ?: return@mapNotNull null
            UpnpService(
                type, s.childText("serviceId"),
                resolve(base, s.childText("controlURL")),
                resolve(base, s.childText("eventSubURL")),
                resolve(base, s.childText("SCPDURL")),
            )
        },
        children = if (depth >= 8) emptyList() else
            e.child("deviceList")?.childrenNamed("device").orEmpty().map { device(it, base, depth + 1) },
        productCap = e.childText("ProductCap"),
    )

    /** [url] made absolute against [base]: absolute URLs kept, `/path` and `path` resolved; null when unusable. */
    fun resolve(base: String, url: String?): String? {
        val u = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val abs = URI(u)
            if (abs.isAbsolute) return@runCatching abs.toString()
            val b = URI(base.trim())
            if (!b.isAbsolute) return@runCatching null
            // A base without a path ("http://h:1") resolves "x" to "http://h:1x" in java.net.URI: give it a "/".
            val fixed = if (b.rawPath.isNullOrEmpty()) URI(b.scheme, b.rawAuthority, "/", null, null) else b
            fixed.resolve(abs).toString()
        }.getOrNull()
    }

    /** The SOAP request for AVTransport `GetTransportInfo`: its `SOAPACTION` header value and body. */
    fun getTransportInfo(serviceType: String = AV_TRANSPORT_1): Pair<String, String> {
        val type = serviceType.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        return "\"$serviceType#GetTransportInfo\"" to
            """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:GetTransportInfo xmlns:u="$type"><InstanceID>0</InstanceID></u:GetTransportInfo></s:Body></s:Envelope>"""
    }

    /** `CurrentTransportState` of a `GetTransportInfo` reply; null for a fault or an unreadable reply. */
    fun parseTransportInfo(xml: String): TransportState? {
        val root = MiniXml.parse(xml) ?: return null
        if (root.descendants().any { it.name == "Fault" }) return null
        return TransportState.of(root.descendants().firstOrNull { it.name == "CurrentTransportState" }?.text)
    }

    /** A sighting of [renderer], described at [description]. */
    fun toSighting(description: UpnpDescription, renderer: UpnpDevice, transport: TransportState? = null): Sighting {
        val av = renderer.avTransport
        val rc = renderer.renderingControl
        val host = description.host
        return Sighting(
            source = Source.Dlna,
            key = renderer.udn?.lowercase(Locale.ROOT) ?: description.location,
            protocol = Protocol.Dlna,
            host = host,
            port = runCatching { URI(description.location).port }.getOrDefault(-1).takeIf { it > 0 } ?: 80,
            capabilities = capabilities(renderer),
            attributes = buildMap {
                renderer.udn?.let { put("udn", it) }
                put("location", description.location)
                av?.controlUrl?.let { put("avTransportControlUrl", it) }
                av?.let { put("avTransportType", it.serviceType) }
                av?.eventSubUrl?.let { put("avTransportEventUrl", it) }
                rc?.controlUrl?.let { put("renderingControlUrl", it) }
                rc?.let { put("renderingControlType", it.serviceType) }
            },
            name = Names.display(renderer.friendlyName),
            model = renderer.modelName,
            manufacturer = renderer.manufacturer,
            kind = kind(renderer),
            p2pAliases = setOfNotNull(renderer.p2pMac),
            activity = transport?.activity ?: Activity.Unknown,
        )
    }

    /**
     * What a renderer can be sent: an audio-only one (a speaker, an AV receiver) only sound; the others video (hence
     * delayed mirroring as a live stream), photos and sound.
     */
    fun capabilities(d: UpnpDevice): Set<Capability> =
        if (kind(d) == DeviceKind.Speaker) setOf(Capability.Audio)
        else setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo)

    fun kind(d: UpnpDevice): DeviceKind {
        val maker = d.manufacturer?.lowercase(Locale.ROOT) ?: ""
        val text = listOfNotNull(d.friendlyName, d.modelName).joinToString(" ").lowercase(Locale.ROOT)
        return when {
            "freebox" in maker || "freebox" in text -> DeviceKind.SetTopBox
            Regex("\\[tv]|\\btv\\b|bravia|oled|qled").containsMatchIn(text) -> DeviceKind.Tv
            listOf("samsung", "lg electronics", "philips", "tp vision", "sony").any { maker.startsWith(it) } -> DeviceKind.Tv
            listOf("sonos", "denon", "marantz", "yamaha", "bose").any { maker.startsWith(it) } -> DeviceKind.Speaker
            else -> DeviceKind.Unknown
        }
    }
}
