package com.allcast.protocol.dlna

import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.discovery.MiniXml
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** XML 1.0 escaping for text and attribute values; characters XML cannot carry (most C0 controls) are dropped. */
object Xml {
    fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when {
                c == '&' -> sb.append("&amp;")
                c == '<' -> sb.append("&lt;")
                c == '>' -> sb.append("&gt;")
                c == '"' -> sb.append("&quot;")
                c == '\'' -> sb.append("&apos;")
                c < ' ' && c != '\t' && c != '\n' && c != '\r' -> Unit
                c == '￾' || c == '￿' -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}

/** One SOAP action of a UPnP service (UDA 1.1 §3.1.1): its `SOAPACTION` header and its envelope. */
object Soap {
    /** The envelope of [action] of [serviceType] with [args] (written in this order, values escaped). */
    fun envelope(serviceType: String, action: String, args: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="utf-8"?>""")
        sb.append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        sb.append("<s:Body><u:").append(action).append(" xmlns:u=\"").append(Xml.escape(serviceType)).append("\">")
        for ((k, v) in args) sb.append('<').append(k).append('>').append(Xml.escape(v)).append("</").append(k).append('>')
        sb.append("</u:").append(action).append("></s:Body></s:Envelope>")
        return sb.toString()
    }

    /** `"urn:schemas-upnp-org:service:AVTransport:1#Play"`, quotes included. */
    fun action(serviceType: String, action: String) = "\"$serviceType#$action\""

    /** The output arguments of a `<u:{action}Response>`, by name; null when the reply has none. */
    fun parseResponse(xml: String, action: String): Map<String, String>? {
        val root = MiniXml.parse(xml) ?: return null
        val response = root.descendants().firstOrNull { it.name == "${action}Response" } ?: return null
        return response.children.associate { it.name to it.text.trim() }
    }

    /** The UPnP error of a fault reply (`s:Fault/detail/UPnPError`), null when it is not one. */
    fun parseFault(xml: String): UpnpError? {
        val root = MiniXml.parse(xml) ?: return null
        val fault = root.descendants().firstOrNull { it.name == "Fault" } ?: return null
        val err = fault.descendants().firstOrNull { it.name == "UPnPError" }
        val code = err?.childText("errorCode")?.toIntOrNull()
        val description = err?.childText("errorDescription") ?: fault.childText("faultstring")
        return UpnpError(code ?: 0, description)
    }
}

/** A UPnP error a renderer answered (UDA 1.1 §3.2.2; AVTransport:1 §2.4; RenderingControl:1 §2.4). */
data class UpnpError(val code: Int, val description: String?) {
    /** What it means for Allcast. */
    fun toCastError(): CastError {
        val d = "UPnP $code${description?.let { " $it" } ?: ""}"
        return when (code) {
            // Invalid Action, Optional Action Not Implemented, Seek mode not supported, Play speed not supported.
            401, 602, 710, 717 -> CastError.NotSupported(d)
            // Transition not available (pause where it cannot): the TV refuses this command in its state.
            701 -> CastError.NotSupported(d)
            // Format not supported for playback, Illegal MIME-type, read error, DRM, unsupported play mode.
            703, 704, 714, 719 -> CastError.MediaNotSupported(d)
            // Transport is locked, Content busy, Action not authorized: another controller holds the TV.
            705, 715, 606 -> CastError.Refused(d)
            // Invalid InstanceID: the renderer's instance went away (restarted).
            718 -> CastError.LinkLost(d)
            // No contents, Resource not found (the TV could not fetch the URL), Illegal seek target, Invalid args…
            else -> CastError.Failed(d)
        }
    }

    companion object {
        const val INVALID_ACTION = 401
        const val NOT_IMPLEMENTED = 602
        const val TRANSITION_NOT_AVAILABLE = 701
        const val FORMAT_NOT_SUPPORTED = 704
        const val TRANSPORT_LOCKED = 705
        const val ILLEGAL_MIME = 714
        const val RESOURCE_NOT_FOUND = 716
    }
}

/** The outcome of an action: its output arguments, the renderer's UPnP error, or a transport failure. */
sealed interface SoapOutcome {
    data class Ok(val out: Map<String, String>) : SoapOutcome
    data class Fault(val error: UpnpError) : SoapOutcome
    data class Failed(val error: CastError) : SoapOutcome
}

fun SoapOutcome.toResult(): CastResult<Map<String, String>> = when (this) {
    is SoapOutcome.Ok -> CastResult.Ok(out)
    is SoapOutcome.Fault -> CastResult.Err(error.toCastError())
    is SoapOutcome.Failed -> CastResult.Err(error)
}

/**
 * Sends SOAP actions to a renderer, one at a time ([mutex]: several TVs mishandle concurrent requests), on the IO
 * dispatcher. A 405 to POST is retried once as `M-POST` with the mandatory extension (UDA 1.1 §3.1.1; go2tv does the
 * same).
 */
class SoapClient(private val http: UpnpHttp) {
    private val mutex = Mutex()

    suspend fun call(controlUrl: String, serviceType: String, action: String, args: List<Pair<String, String>> = emptyList()): SoapOutcome =
        mutex.withLock {
            withContext(Dispatchers.IO) { callBlocking(controlUrl, serviceType, action, args) }
        }

    fun callBlocking(controlUrl: String, serviceType: String, action: String, args: List<Pair<String, String>>): SoapOutcome {
        val body = Soap.envelope(serviceType, action, args).toByteArray(Charsets.UTF_8)
        return try {
            var reply = http.request("POST", controlUrl, postHeaders(serviceType, action), body)
            if (reply.status == 405) reply = http.request("M-POST", controlUrl, mPostHeaders(serviceType, action), body)
            interpret(reply, action)
        } catch (e: NotLocalException) {
            SoapOutcome.Failed(CastError.Unreachable(e.message))
        } catch (e: SocketTimeoutException) {
            SoapOutcome.Failed(CastError.Timeout("$action: ${e.message}"))
        } catch (e: IOException) {
            SoapOutcome.Failed(CastError.Unreachable("$action: $e"))
        }
    }

    private fun interpret(reply: HttpReply, action: String): SoapOutcome {
        val text = reply.text
        if (reply.status in 200..299) {
            Soap.parseResponse(text, action)?.let { return SoapOutcome.Ok(it) }
            // A 200 without the response element: some renderers answer an empty body to actions without outputs.
            Soap.parseFault(text)?.let { return SoapOutcome.Fault(it) }
            return SoapOutcome.Ok(emptyMap())
        }
        Soap.parseFault(text)?.let { return SoapOutcome.Fault(it) }
        return when (reply.status) {
            405, 501 -> SoapOutcome.Failed(CastError.NotSupported("$action: HTTP ${reply.status}"))
            403 -> SoapOutcome.Failed(CastError.Refused("$action: HTTP 403"))
            else -> SoapOutcome.Failed(CastError.Failed("$action: HTTP ${reply.status}"))
        }
    }

    companion object {
        fun postHeaders(serviceType: String, action: String) = listOf(
            "CONTENT-TYPE" to "text/xml; charset=\"utf-8\"",
            "SOAPACTION" to Soap.action(serviceType, action),
        )

        fun mPostHeaders(serviceType: String, action: String) = listOf(
            "CONTENT-TYPE" to "text/xml; charset=\"utf-8\"",
            "MAN" to "\"http://schemas.xmlsoap.org/soap/envelope/\"; ns=01",
            "01-SOAPACTION" to Soap.action(serviceType, action),
        )
    }
}
