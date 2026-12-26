package com.allcast.protocol.airplay

import com.allcast.cast.RunningApp
import com.allcast.cast.TvAnswer
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** `GET /info` asked before a cast takes a TV that announced an AirPlay session. */
class AirPlayInUseTest {
    private val asked = ArrayList<String>()

    private fun answer(statusFlags: Int?): TvAnswer = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val flags = statusFlags?.let { "<key>statusFlags</key><integer>$it</integer>" }.orEmpty()
        val body = """<?xml version="1.0"?><plist version="1.0"><dict><key>deviceID</key><string>AA:BB:CC:00:00:31</string>
            |<key>features</key><integer>1234</integer><key>name</key><string>TV</string>$flags</dict></plist>""".trimMargin()
        val t = thread(isDaemon = true) {
            server.accept().use { s ->
                asked += s.getInputStream().bufferedReader().readLine()
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                s.getOutputStream().flush()
            }
        }
        runBlocking { AirPlayProtocol().inUse(Endpoint(Protocol.AirPlay, "127.0.0.1", server.localPort, emptySet()), null) }.also { t.join(2_000) }
    }

    @Test fun theSessionFlag() {
        assertEquals(TvAnswer.Runs(RunningApp()), answer(0x20044))
        assertEquals(TvAnswer.Free, answer(0x44))
        assertEquals(TvAnswer.Silent, answer(null))
        // Nothing else was sent to the TV.
        assertEquals(3, asked.size)
        assertEquals(true, asked.all { it.startsWith("GET /info") })
    }

    @Test fun nobodyThere() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(TvAnswer.Silent, runBlocking { AirPlayProtocol().inUse(Endpoint(Protocol.AirPlay, "127.0.0.1", port, emptySet()), null) })
    }
}
