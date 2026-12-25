package com.allcast.cast

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The last crash: written atomically and capped, scrubbed of local addresses and files, read back next launch, cleared, chained. */
class CrashLogTest {
    private val dir: File = Files.createTempDirectory("crashlog").toFile()
    private val file = File(dir, "no_backup/last_crash.txt")
    private var now = 1_765_000_000_000L
    private fun log() = CrashLog(file, "0.7", clock = { now })

    @After fun cleanUp() { dir.deleteRecursively() }

    @Test fun writesTheCrashAndANewLaunchReadsItBack() {
        val error = IllegalStateException("boom", RuntimeException("inner cause"))
        log().write(Thread("cast-io"), error)
        assertTrue(file.isFile)
        assertFalse(File(file.parentFile, "last_crash.txt.tmp").exists())

        val c = log().last.value!!
        assertEquals(now, c.at)
        assertEquals("0.7", c.version)
        assertEquals("cast-io", c.thread)
        assertEquals("java.lang.IllegalStateException", c.exception)
        assertEquals("boom", c.message)
        assertTrue(c.trace.startsWith("java.lang.IllegalStateException: boom"))
        assertTrue("the cause is in the trace", "Caused by: java.lang.RuntimeException: inner cause" in c.trace)
        assertTrue("a frame of this test", "CrashLogTest.writesTheCrashAndANewLaunchReadsItBack" in c.trace)
        assertTrue(c.text().startsWith("Last crash · "))
    }

    @Test fun onlyTheLastCrashIsKept() {
        log().write(Thread("a"), RuntimeException("first"))
        now += 60_000
        log().write(Thread("b"), RuntimeException("second"))
        val c = log().last.value!!
        assertEquals("second", c.message)
        assertEquals("b", c.thread)
        assertFalse("first" in file.readText())
    }

    @Test fun aMultiLineMessageRoundTrips() {
        log().write(Thread("main"), IllegalArgumentException("line one\nline two\\n not a break"))
        assertEquals("line one\nline two\\n not a break", log().last.value!!.message)
    }

    @Test fun theFileIsCapped() {
        // A deep recursion's trace (thousands of frames) and a huge message.
        fun deep(n: Int): Nothing = if (n == 0) throw IllegalStateException("x".repeat(100_000)) else deep(n - 1)
        val error = runCatching { deep(3000) }.exceptionOrNull()!!
        log().write(Thread("main"), error)
        assertTrue("${file.length()} bytes", file.length() <= CrashLog.MAX_BYTES)
        val c = log().last.value!!
        assertEquals(CrashLog.MAX_MESSAGE, c.message!!.length)
        assertTrue(c.trace.endsWith("… (cut)"))
        // Multi-byte characters too.
        log().write(Thread("main"), IllegalStateException("é€😀".repeat(20_000)))
        assertTrue("${file.length()} bytes", file.length() <= CrashLog.MAX_BYTES)
        assertNotNull(log().last.value)
    }

    @Test fun localAddressesAreScrubbed() {
        log().write(
            Thread("main"),
            java.net.ConnectException(
                "connect to /192.168.1.30:8009 from 10.0.0.2 (aa:BB:cc:12:34:56, 00-11-22-33-44-55) via fe80::1c2b:3ff:fe4d:5e6f%wlan0 " +
                    "and 2a01:e0a:1f2:3b40:9c1d:22ff:fe33:4455 at 21:04:19",
            ),
        )
        val text = file.readText()
        listOf("192.168", "10.0.0.2", "aa:BB", "00-11-22", "fe80", "2a01", "wlan0").forEach {
            assertFalse("$it in $text", it in text)
        }
        val c = log().last.value!!
        assertEquals(
            "connect to /<ip>:8009 from <ip> (<mac>, <mac>) via <ip6> and <ip6> at 21:04:19",
            c.message,
        )
        // A frame's file and line stay readable.
        assertTrue(Regex("""\(CrashLogTest\.kt:\d+\)""").containsMatchIn(c.trace))
    }

    /** No path, name or URI of a photo or a video, nor of the app's own files, in the message or the trace. */
    @Test fun filesAreScrubbed() {
        log().write(
            Thread("main"),
            IllegalStateException(
                "No item at content://media/external/images/media/1234: gone",
                java.io.FileNotFoundException("/storage/emulated/0/DCIM/Camera/IMG_2024.jpg: open failed: ENOENT (No such file or directory)"),
            ),
        )
        assertEquals("No item at <uri>: gone", log().last.value!!.message)
        val text = file.readText()
        listOf("content://", "1234", "/storage", "IMG_2024").forEach { assertFalse("$it in $text", it in text) }
        assertTrue("<path>: open failed: ENOENT (No such file or directory)" in text)

        // Names with spaces, dots and brackets go whole.
        assertEquals("<path> (No such file)", CrashLog.scrub("/sdcard/WhatsApp Images/WhatsApp Image 2024-12-25 at 10.00.00 (2).jpeg (No such file)"))
        assertEquals("<path>: EACCES", CrashLog.scrub("/storage/1A2B-3C4D/Vacances d’été/[Rome] plage.3gp: EACCES"))
        assertEquals("cannot open <path>", CrashLog.scrub("cannot open file:///storage/emulated/0/Movies/My film.mp4"))
        assertEquals("dlopen failed: library \"<path>\" not found", CrashLog.scrub("dlopen failed: library \"/data/app/~~a1==/com.allcast-b2==/lib/arm64/liba.so\" not found"))
        assertEquals("<path> is a directory", CrashLog.scrub("/data/user/0/com.allcast/cache is a directory"))
        assertEquals("(<path>) [<uri>]", CrashLog.scrub("(/data/data/com.allcast/files) [file:///android_asset/x]"))
    }

    @Test fun scrubLeavesTheRestAlone() {
        assertEquals("Foo.kt:123 at 21:04:19, v0.7 Foo::bar", CrashLog.scrub("Foo.kt:123 at 21:04:19, v0.7 Foo::bar"))
        assertEquals("at com.allcast.data.Repo.load(Repo.kt:12) https://tv/data/x /database", CrashLog.scrub("at com.allcast.data.Repo.load(Repo.kt:12) https://tv/data/x /database"))
        assertEquals("<ip>", CrashLog.scrub("255.255.255.0"))
        assertEquals("[<ip6>]:7000", CrashLog.scrub("[::1]:7000"))
    }

    @Test fun clearDeletesIt() {
        log().write(Thread("main"), RuntimeException("x"))
        val l = log()
        assertNotNull(l.last.value)
        l.clear()
        assertNull(l.last.value)
        assertFalse(file.exists())
        assertNull(log().last.value)
    }

    @Test fun noFileOrAForeignOneIsNoCrash() {
        assertNull(log().last.value)
        file.parentFile!!.mkdirs()
        file.writeText("not a crash\n\nat all")
        assertNull(log().last.value)
        file.writeText("")
        assertNull(log().last.value)
    }

    @Test fun theHandlerRunsBeforeWritesThenChains() {
        val order = ArrayList<String>()
        val error = RuntimeException("chained")
        var got: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { _, e -> order += "previous"; got = e }
        val l = log()
        l.handler(previous) { order += "before" }.uncaughtException(Thread("t"), error)
        assertEquals(listOf("before", "previous"), order)
        assertSame(error, got)
        assertEquals("chained", l.last.value!!.message)
    }

    @Test fun theHandlerChainsEvenWhenBeforeAndWritingFail() {
        // The folder cannot be made: a file stands where it should be.
        File(dir, "no_backup").writeText("in the way")
        var chained = false
        log().handler({ _, _ -> chained = true }) { error("volume") }.uncaughtException(Thread("t"), RuntimeException("x"))
        assertTrue(chained)
    }

    /**
     * A thread with no handler of its own ends in the default one, as kotlinx.coroutines hands a coroutine's unhandled
     * exception to its thread's handler. (A coroutine is not thrown here: kotlinx-coroutines-test, on this classpath,
     * collects such exceptions and fails the next runTest of the JVM with them.)
     */
    @Test fun aThreadCrashReachesTheDefaultHandler() {
        val saved = Thread.getDefaultUncaughtExceptionHandler()
        val done = CountDownLatch(1)
        Thread.setDefaultUncaughtExceptionHandler(log().handler({ _, _ -> done.countDown() }))
        try {
            Thread({ throw IllegalStateException("in a worker") }, "allcast-worker").start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            val c = log().last.value!!
            assertEquals("in a worker", c.message)
            assertEquals("allcast-worker", c.thread)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(saved)
        }
    }
}
