package com.allcast.cast

import java.io.File
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The cause of Allcast's last crash, kept on this phone only, so that the technical journal (Réglages, « Journal
 * technique ») can show it at the next launch and the user can copy it to the developer themselves. Nothing is ever
 * sent: the file stays in the app's private no-backup folder (Context.noBackupFilesDir, never backed up nor moved to a
 * new phone; data_extraction_rules.xml excludes the whole app anyway) until the user clears it or a newer crash
 * replaces it.
 *
 * Only the last crash, capped at [MAX_BYTES]: the time, the app's version, the thread's name, the exception's class,
 * its message and the stack trace (its causes included). Dotted IPv4 addresses, MAC-looking strings, IPv6 addresses
 * and what names a file of the phone (a photo, a video) are scrubbed from the message and the trace ([scrub]). A TV's
 * name or a network's name inside an exception's message cannot be told apart from other words and may remain: the
 * journal's copy is marked sensitive.
 *
 * Coroutines: an exception no CoroutineExceptionHandler takes goes to the thread's uncaught-exception handler, which
 * ends in the default one ([handler]), so a coroutine's crash is written like any other.
 */
class CrashLog(
    /** The file of the last crash (noBackupFilesDir/last_crash.txt in the app). */
    private val file: File,
    /** The app's version, written with the crash. */
    private val version: String,
    /** Wall clock, in ms since the epoch. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Crash(
        /** ms since the epoch. */
        val at: Long,
        val version: String,
        val thread: String,
        /** The exception's class name (« java.lang.IllegalStateException »). */
        val exception: String,
        val message: String?,
        /** The whole stack trace, causes included, scrubbed and possibly cut. */
        val trace: String,
    ) {
        /** As copied with the journal: a header line, then the trace. Technical words, untranslated. */
        fun text(): String = buildString {
            append("Last crash · ").append(stamp(at)).append(" · Allcast ").append(version)
            append(" · thread ").append(thread).append('\n')
            append(trace)
        }.trimEnd()
    }

    private val _last = MutableStateFlow<Crash?>(null)
    @Volatile private var loaded = false

    /** The last crash written (by an earlier run), read from the file the first time it is asked for. */
    val last: StateFlow<Crash?>
        get() {
            if (!loaded) synchronized(this) {
                if (!loaded) { _last.value = runCatching { read() }.getOrNull(); loaded = true }
            }
            return _last.asStateFlow()
        }

    /**
     * Writes [error], thrown on [thread], as the last crash (replacing the one before). Synchronous and atomic: the
     * whole file is written next to it, synced, then renamed over it, so a process killed half-way leaves the previous
     * crash or the new one, never half of one. Never throws.
     */
    fun write(thread: Thread, error: Throwable) {
        runCatching {
            val crash = crashOf(thread.name, error)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(encode(crash).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            _last.value = crash
            loaded = true
        }
    }

    /** Forgets the last crash (the journal's « Effacer »). */
    fun clear() {
        runCatching { file.delete() }
        _last.value = null
        loaded = true
    }

    /**
     * The default uncaught-exception handler: runs [before] (giving the phone's volume back), writes the crash, then
     * hands it to [previous] (Android's own, which reports it and ends the process). With none before (a bare JVM, the
     * tests), the trace is printed as the JVM would have. Whatever fails here, [previous] still runs.
     */
    fun handler(previous: Thread.UncaughtExceptionHandler?, before: () -> Unit = {}) =
        Thread.UncaughtExceptionHandler { thread, error ->
            runCatching(before)
            write(thread, error)
            if (previous != null) previous.uncaughtException(thread, error) else error.printStackTrace()
        }

    /** Test seam: the screenshot tests show a fixed crash. No screen calls it. */
    internal fun seed(crash: Crash?) {
        _last.value = crash
        loaded = true
    }

    private fun crashOf(thread: String, error: Throwable): Crash {
        val message = error.message?.let { scrub(it).take(MAX_MESSAGE) }
        var trace = scrub(error.stackTraceToString())
        val crash = Crash(clock(), version.take(64), scrub(thread).take(128), error.javaClass.name, message, trace)
        // The cap is on the encoded file: the trace is cut to what is left once the rest is written.
        val rest = encode(crash.copy(trace = "")).toByteArray(Charsets.UTF_8).size + CUT.toByteArray(Charsets.UTF_8).size
        val room = (MAX_BYTES - rest).coerceAtLeast(0)
        if (trace.toByteArray(Charsets.UTF_8).size > room) {
            // A character is at most 4 bytes in UTF-8 (2 chars for a surrogate pair): cut by chars, then trim to fit.
            trace = trace.take(room)
            while (trace.toByteArray(Charsets.UTF_8).size > room) trace = trace.dropLast(maxOf(1, trace.length / 64))
            trace += CUT
        }
        return crash.copy(trace = trace)
    }

    private fun read(): Crash? {
        if (!file.isFile || file.length() > MAX_BYTES * 2L) return null
        return decode(file.readText(Charsets.UTF_8))
    }

    companion object {
        /** The whole file is never longer. */
        const val MAX_BYTES = 32 * 1024
        const val MAX_MESSAGE = 1024
        private const val MAGIC = "allcast-crash 1"
        private const val CUT = "\n… (cut)"

        private val IPV4 = Regex("""(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])""")
        private val MAC = Regex("""(?<![0-9A-Fa-f:-])[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}(?![0-9A-Fa-f:-])""")
        /** Candidates for IPv6 (hex groups and colons, with a zone); kept only with « :: » or 7 colons (see [scrub]). */
        private val IPV6 = Regex("""(?<![0-9A-Za-z:])[0-9A-Fa-f:]*:[0-9A-Fa-f:]*:[0-9A-Fa-f:]*(?:%[\w.]+)?(?![0-9A-Za-z:])""")

        /**
         * A file's path in the phone's storage, `file://` or not. A name may hold spaces (« WhatsApp Image 2024-12-25 at
         * 10.00.00 (2).jpeg »): it goes to the line's last extension before a « : » or a quote, else to the next space.
         */
        private val PATH = Regex(
            """(?<![\w.])(?:file://)?/(?:storage|sdcard|data)/(?:[^\r\n":]{0,512}\.(?=\d*[A-Za-z])[A-Za-z0-9]{2,5}(?![\w.]))?[^\s":)\]]*""",
        )
        /** Any other `content://` or `file://` URI. */
        private val URI = Regex("""\b(?:content|file)://[^\s")\]]*(?<![:,;.])""")

        /**
         * Takes out of [text] the files of the phone (paths, « <path> », and URIs, « <uri> ») and the local addresses:
         * dotted IPv4 (« <ip> »), MAC-looking strings (« <mac> ») and IPv6 (« <ip6> »). A stack frame's
         * « (File.kt:123) » and a clock's « 21:04:19 » are left alone.
         */
        fun scrub(text: String): String = text
            .replace(PATH, "<path>")
            .replace(URI, "<uri>")
            .replace(MAC, "<mac>")
            .replace(IPV4, "<ip>")
            .replace(IPV6) { m ->
                val v = m.value.substringBefore('%')
                if ("::" in v || v.count { it == ':' } == 7) "<ip6>" else m.value
            }

        /** A crash's time, as the journal shows it: the date and the time, in the phone's language. */
        fun stamp(at: Long, locale: Locale = Locale.getDefault()): String =
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, locale).format(Date(at))

        /** One header per line (a key, « = », a value with its line breaks escaped), a blank line, then the trace. */
        internal fun encode(c: Crash): String = buildString {
            append(MAGIC).append('\n')
            append("at=").append(c.at).append('\n')
            append("version=").append(esc(c.version)).append('\n')
            append("thread=").append(esc(c.thread)).append('\n')
            append("exception=").append(esc(c.exception)).append('\n')
            if (c.message != null) append("message=").append(esc(c.message)).append('\n')
            append('\n').append(c.trace)
        }

        internal fun decode(text: String): Crash? {
            val head = text.substringBefore("\n\n", missingDelimiterValue = "")
            if (head.isEmpty()) return null
            val lines = head.split('\n')
            if (lines.first() != MAGIC) return null
            val fields = lines.drop(1).associate { it.substringBefore('=') to unesc(it.substringAfter('=', "")) }
            return Crash(
                at = fields["at"]?.toLongOrNull() ?: return null,
                version = fields["version"] ?: return null,
                thread = fields["thread"] ?: return null,
                exception = fields["exception"] ?: return null,
                message = fields["message"],
                trace = text.substringAfter("\n\n"),
            )
        }

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

        private fun unesc(s: String) = buildString {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) { 'n' -> append('\n'); 'r' -> append('\r'); else -> append(s[i + 1]) }
                    i += 2
                } else { append(c); i++ }
            }
        }
    }
}
