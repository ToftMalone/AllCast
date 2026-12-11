package com.allcast.protocol.dlna

import com.allcast.cast.CastResult
import com.allcast.cast.map
import com.allcast.discovery.MiniXml
import com.allcast.discovery.TransportState

/** One UPnP service of the renderer: where to send its actions, with which exact type (`:1`, `:2`…). */
data class ServiceRef(val controlUrl: String, val serviceType: String, val scpdUrl: String? = null)

/**
 * What a service description (SCPD, UDA 1.1 §2.5) says: the actions it has, the allowed values and ranges of its
 * state variables. [actions] null: unknown (no SCPD), then every action is tried.
 */
data class ServiceInfo(
    val actions: Set<String>?,
    val allowedValues: Map<String, List<String>> = emptyMap(),
    val ranges: Map<String, LongRange> = emptyMap(),
) {
    fun has(action: String): Boolean = actions?.contains(action) ?: true

    companion object {
        val Unknown = ServiceInfo(null)

        fun parse(xml: String): ServiceInfo? {
            val root = MiniXml.parse(xml) ?: return null
            if (root.name != "scpd") return null
            val actions = root.child("actionList")?.childrenNamed("action").orEmpty().mapNotNull { it.childText("name") }.toSet()
            val vars = root.child("serviceStateTable")?.childrenNamed("stateVariable").orEmpty()
            val allowed = vars.mapNotNull { v ->
                val name = v.childText("name") ?: return@mapNotNull null
                val list = v.child("allowedValueList")?.childrenNamed("allowedValue")?.mapNotNull { it.text.trim().ifEmpty { null } }
                list?.let { name to it }
            }.toMap()
            val ranges = vars.mapNotNull { v ->
                val name = v.childText("name") ?: return@mapNotNull null
                val r = v.child("allowedValueRange") ?: return@mapNotNull null
                val min = r.childText("minimum")?.toLongOrNull() ?: return@mapNotNull null
                val max = r.childText("maximum")?.toLongOrNull() ?: return@mapNotNull null
                if (max <= min) null else name to (min..max)
            }.toMap()
            return ServiceInfo(actions, allowed, ranges)
        }
    }
}

/** `GetTransportInfo`. */
data class TransportInfo(val state: TransportState?, val status: String?, val speed: String?) {
    /** `CurrentTransportStatus` = `ERROR_OCCURRED`. */
    val failed: Boolean get() = status.equals("ERROR_OCCURRED", ignoreCase = true)
}

/** `GetPositionInfo`; times in ms, null when the renderer says `NOT_IMPLEMENTED` or nothing. */
data class PositionInfo(val trackDurationMs: Long?, val relTimeMs: Long?, val absTimeMs: Long?, val trackUri: String?)

/** `GetMediaInfo`. */
data class MediaInfo(val currentUri: String?, val mediaDurationMs: Long?)

/**
 * The renderer's AVTransport, RenderingControl and ConnectionManager actions (AVTransport:1, RenderingControl:1,
 * ConnectionManager:1 service templates), all on instance 0, through [soap].
 */
class Renderer(
    private val soap: SoapClient,
    val avTransport: ServiceRef,
    val renderingControl: ServiceRef? = null,
    val connectionManager: ServiceRef? = null,
) {
    private suspend fun av(action: String, vararg args: Pair<String, String>) =
        soap.call(avTransport.controlUrl, avTransport.serviceType, action, listOf("InstanceID" to "0") + args)

    private suspend fun rc(action: String, vararg args: Pair<String, String>): SoapOutcome {
        val s = renderingControl ?: return SoapOutcome.Fault(UpnpError(UpnpError.INVALID_ACTION, "no RenderingControl"))
        return soap.call(s.controlUrl, s.serviceType, action, listOf("InstanceID" to "0") + args)
    }

    suspend fun setAVTransportURI(uri: String, metadata: String): SoapOutcome =
        av("SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to metadata)

    suspend fun play(): SoapOutcome = av("Play", "Speed" to "1")
    suspend fun pause(): SoapOutcome = av("Pause")
    suspend fun stop(): SoapOutcome = av("Stop")

    /** [unit] `REL_TIME` (or `ABS_TIME`), [target] as [UpnpTime.target] writes it. */
    suspend fun seek(unit: String, target: String): SoapOutcome = av("Seek", "Unit" to unit, "Target" to target)

    suspend fun transportInfo(): CastResult<TransportInfo> = av("GetTransportInfo").toResult().map {
        TransportInfo(TransportState.of(it["CurrentTransportState"]), it["CurrentTransportStatus"], it["CurrentSpeed"])
    }

    suspend fun positionInfo(): CastResult<PositionInfo> = av("GetPositionInfo").toResult().map {
        PositionInfo(UpnpTime.parse(it["TrackDuration"]), UpnpTime.parse(it["RelTime"]), UpnpTime.parse(it["AbsTime"]), uri(it["TrackURI"]))
    }

    suspend fun mediaInfo(): CastResult<MediaInfo> = av("GetMediaInfo").toResult().map {
        MediaInfo(uri(it["CurrentURI"]), UpnpTime.parse(it["MediaDuration"]))
    }

    suspend fun volume(): CastResult<Int> = rc("GetVolume", "Channel" to "Master").toResult().map {
        it["CurrentVolume"]?.trim()?.toIntOrNull() ?: -1
    }

    suspend fun setVolume(volume: Int): SoapOutcome = rc("SetVolume", "Channel" to "Master", "DesiredVolume" to volume.toString())

    suspend fun mute(): CastResult<Boolean> = rc("GetMute", "Channel" to "Master").toResult().map {
        it["CurrentMute"]?.trim().let { m -> m == "1" || m.equals("true", ignoreCase = true) }
    }

    suspend fun setMute(muted: Boolean): SoapOutcome = rc("SetMute", "Channel" to "Master", "DesiredMute" to if (muted) "1" else "0")

    /** ConnectionManager `GetProtocolInfo` → its `Sink`; Err when the renderer has no ConnectionManager or fails. */
    suspend fun sinkProtocols(): CastResult<SinkProtocols> {
        val cm = connectionManager ?: return CastResult.Err(com.allcast.cast.CastError.NotSupported("no ConnectionManager"))
        return soap.call(cm.controlUrl, cm.serviceType, "GetProtocolInfo").toResult().map { SinkProtocols.parse(it["Sink"]) }
    }

    private fun uri(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() && !it.equals("NOT_IMPLEMENTED", ignoreCase = true) }
}
