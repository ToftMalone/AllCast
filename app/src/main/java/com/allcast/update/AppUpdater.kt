package com.allcast.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.allcast.R
import com.allcast.util.S

/** A GitHub release newer than the installed version. */
data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long,
    /** Hex SHA-256 announced by GitHub for the asset, when available. */
    val sha256: String?,
)

private val NotesBlock = Regex("""<!--\s*([A-Za-z]{2,3}(?:-[A-Za-z0-9]+)?)[ \t]*\r?\n(.*?)-->""", RegexOption.DOT_MATCHES_ALL)

/**
 * Release notes in the phone's language. A release body is written in English, with each translation hidden in an
 * HTML comment that GitHub does not show: `<!-- fr` on its own line, the French notes, then `-->`.
 */
fun localizedNotes(body: String, language: String = java.util.Locale.getDefault().language): String {
    NotesBlock.findAll(body).firstOrNull { it.groupValues[1].substringBefore('-').equals(language, true) }
        ?.let { return it.groupValues[2].trim() }
    return body.replace(NotesBlock, "").trim()
}

/** One published release, for the changelog. */
data class ReleaseNote(val tag: String, val publishedAt: String, val notes: String)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMs: Long) : UpdateState
    /** A newer release exists; nothing is downloaded until the user asks for it. */
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateState

    /** The APK is downloaded; Android must be allowed to install apps from this one. */
    data class NeedsPermission(val info: UpdateInfo) : UpdateState
    data class Installing(val info: UpdateInfo) : UpdateState
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/** Compares dotted versions ("0.10" > "0.9"); a leading "v" and any suffix after "-" are ignored. */
fun isNewerVersion(remote: String, local: String): Boolean {
    fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V").substringBefore('-').split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
    val a = parts(remote)
    val b = parts(local)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

/** GitHub answered with an HTTP [code] other than the one expected. */
class GitHubAnswer(val code: Int) : IOException("GitHub answered HTTP $code")

/** The downloaded file is not the release (its fingerprint, its size): [message] says so in the phone's language. */
class RejectedApk(message: String) : IOException(message)

/**
 * Why a request to GitHub failed, in a few words in the phone's language: no network, GitHub silent, its rate limit,
 * a file that is not the release, else a generic error. Never the exception's own (English, technical) text.
 */
fun updateFailureReason(e: Throwable): String = when (e) {
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> S(R.string.update_error_offline)
    is SocketTimeoutException -> S(R.string.update_error_timeout)
    is GitHubAnswer -> S(if (e.code == 403 || e.code == 429) R.string.update_error_limit else R.string.update_error_generic)
    is RejectedApk -> e.message ?: S(R.string.update_error_generic)
    else -> S(R.string.update_error_generic)
}

/**
 * Looks for a newer release of the app on GitHub, downloads its APK and hands it to the system
 * installer, all without leaving the app. Android still asks the user to confirm the install. What fails is said in a
 * few words; the technical detail goes to [log] (the technical log), never on screen.
 */
open class AppUpdater(
    private val context: Context,
    private val currentVersion: String,
    private val repo: String = "ToftMalone/AllCast",
    private val log: (String) -> Unit = {},
) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    open val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Newer release found by the last check, kept after « Plus tard » so the settings can still offer it. */
    private val _latest = MutableStateFlow<UpdateInfo?>(null)
    open val latest: StateFlow<UpdateInfo?> = _latest.asStateFlow()

    val lastCheckMs: Long get() = prefs.getLong("last_check", 0L)

    /** What failed ([what]: "check", "download"…) in a few words for the screen; the exception goes to the log. */
    fun failure(what: String, e: Throwable): String {
        log("$what: ${e.javaClass.simpleName}: ${e.message}")
        return updateFailureReason(e)
    }

    /** Parses the JSON of "releases/latest"; null when it has no APK asset or is not newer. */
    fun parse(json: String): UpdateInfo? {
        val o = JSONObject(json)
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val tag = o.getString("tag_name")
        val assets = o.optJSONArray("assets") ?: return null
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk", true) } ?: return null
        val url = apk.getString("browser_download_url")
        // Only ever download from this repository's releases.
        if (!url.startsWith("https://github.com/$repo/releases/download/")) return null
        return UpdateInfo(
            version = tag.removePrefix("v"), tag = tag, notes = localizedNotes(o.optString("body")), apkUrl = url, sizeBytes = apk.optLong("size"),
            sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
        ).takeIf { isNewerVersion(tag, currentVersion) }
    }

    /** Parses the JSON of "releases": published (non-draft, non-prerelease) ones, newest first. */
    fun parseReleases(json: String): List<ReleaseNote> {
        val a = org.json.JSONArray(json)
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
            .map { ReleaseNote(it.getString("tag_name"), it.optString("published_at"), localizedNotes(it.optString("body"))) }
            .sortedWith { x, y -> if (isNewerVersion(x.tag, y.tag)) -1 else if (isNewerVersion(y.tag, x.tag)) 1 else 0 }
    }

    /** Release notes of every published version, as written on GitHub. */
    open suspend fun releases(): List<ReleaseNote> = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/$repo/releases?per_page=50").openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "Allcast/$currentVersion")
        try {
            if (c.responseCode != 200) throw GitHubAnswer(c.responseCode)
            parseReleases(c.inputStream.bufferedReader().readText())
        } finally {
            c.disconnect()
        }
    }

    /** Asks GitHub for the latest release. With [autoInstall] a newer one is downloaded and installed right away. */
    open suspend fun check(autoInstall: Boolean, force: Boolean = false) {
        val busy = _state.value
        if (busy is UpdateState.Checking || busy is UpdateState.Downloading || busy is UpdateState.Installing) return
        if (!force && System.currentTimeMillis() - lastCheckMs < CheckEveryMs) return
        _state.value = UpdateState.Checking
        val info = try {
            withContext(Dispatchers.IO) {
                val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "Allcast/$currentVersion")
                try {
                    when (c.responseCode) {
                        404 -> null // no release published yet
                        200 -> parse(c.inputStream.bufferedReader().readText())
                        else -> throw GitHubAnswer(c.responseCode)
                    }
                } finally {
                    c.disconnect()
                }
            }
        } catch (e: CancellationException) {
            _state.value = UpdateState.Idle
            throw e
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(S(R.string.update_check_failed, failure("check", e)))
            return
        }
        prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
        _latest.value = info
        if (info == null) {
            _state.value = UpdateState.UpToDate(System.currentTimeMillis())
        } else {
            if (autoInstall) {
                _state.value = UpdateState.Downloading(info, 0f)
                downloadAndInstall(info)
            } else {
                _state.value = UpdateState.Available(info)
            }
        }
    }

    /** The download running, so that « Annuler » can stop it. */
    @Volatile private var download: Job? = null

    /**
     * Downloads the APK (verifying its SHA-256 when GitHub announced one) then starts the install. The banner shows the
     * download, with « Annuler », from the start: while GitHub answers too, not only once the first bytes arrive.
     */
    open suspend fun downloadAndInstall(info: UpdateInfo) {
        val job = currentCoroutineContext()[Job]
        download = job
        _state.value = UpdateState.Downloading(info, 0f)
        val file = try {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
                val out = File(dir, "Allcast-${info.tag}.apk")
                val c = URL(info.apkUrl).openConnection() as HttpURLConnection
                c.connectTimeout = 10_000; c.readTimeout = 20_000
                c.setRequestProperty("User-Agent", "Allcast/$currentVersion")
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    if (c.responseCode != 200) throw GitHubAnswer(c.responseCode)
                    val total = c.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
                    c.inputStream.use { input ->
                        out.outputStream().use { o ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var lastEmit = 0L
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n); digest.update(buf, 0, n); done += n
                                // An APK far bigger than announced is not the release: stop before it fills the storage.
                                if (done > MaxApkBytes) throw RejectedApk(S(R.string.update_wrong_sha256))
                                val now = System.nanoTime()
                                if (total > 0 && now - lastEmit > 100_000_000L) {
                                    lastEmit = now; _state.value = UpdateState.Downloading(info, (done.toFloat() / total).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                } finally {
                    c.disconnect()
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (info.sha256 != null && !info.sha256.equals(hex, true)) {
                    out.delete(); throw RejectedApk(S(R.string.update_wrong_sha256))
                }
                out
            }
        } catch (e: CancellationException) {
            cancelled()
            throw e
        } catch (e: Exception) {
            // Cancelled while it connected or read: the connection's own error says nothing the user needs to see.
            if (job?.isActive == false) {
                cancelled()
                throw CancellationException("Download cancelled").apply { initCause(e) }
            }
            downloadFailed(e, info)
            return
        } finally {
            if (download === job) download = null
        }
        pending = file to info
        install()
    }

    /** « Annuler »: nothing is left behind, and the banner goes. */
    private fun cancelled() {
        runCatching { File(context.cacheDir, "updates").deleteRecursively() }
        if (_state.value is UpdateState.Downloading) _state.value = UpdateState.Idle
    }

    private fun downloadFailed(e: Exception, info: UpdateInfo) {
        _state.value = when (e) {
            // Already a whole sentence (« Empreinte SHA-256 incorrecte : … »), not one more after « Téléchargement
            // impossible : ».
            is RejectedApk -> UpdateState.Failed(failure("download", e), info)
            else -> UpdateState.Failed(S(R.string.update_download_failed, failure("download", e)), info)
        }
    }

    private var pending: Pair<File, UpdateInfo>? = null

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user allows this app to install packages. */
    fun openInstallPermissionSettings() {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Installs the downloaded APK, or asks for the permission it needs first. Safe to call again after granting it. */
    open suspend fun install() {
        val (file, info) = pending ?: return
        if (!canInstall()) {
            _state.value = UpdateState.NeedsPermission(info); return
        }
        _state.value = UpdateState.Installing(info)
        try {
            withContext(Dispatchers.IO) {
                val installer = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    file.inputStream().use { input ->
                        session.openWrite("update.apk", 0, file.length()).use { out ->
                            input.copyTo(out); session.fsync(out)
                        }
                    }
                    val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                    val pi = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    session.commit(pi.intentSender)
                }
            }
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(S(R.string.update_install_failed, failure("install", e)), info)
        }
    }

    internal fun onInstallStatus(status: Int, message: String?) {
        val info = pending?.second
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateState.Failed(S(R.string.update_install_cancelled), info)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                UpdateState.Failed(S(R.string.update_signature_differs), info)
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateState.Failed(S(R.string.update_not_enough_storage), info)
            else -> {
                // The installer's own message is technical (and in English): it goes to the log.
                log("install: status $status: $message")
                UpdateState.Failed(S(R.string.update_install_failed_code, status), info)
            }
        }
    }

    /** A failed check at launch (no network) is not worth a banner; failed downloads and installs still are. */
    fun forgetFailedCheck() {
        val s = _state.value
        if (s is UpdateState.Failed && s.info == null) _state.value = UpdateState.Idle
    }

    /** « Plus tard » : hides the proposal until the next launch or the next manual check. */
    fun postpone() {
        if (_state.value is UpdateState.Available) _state.value = UpdateState.Idle
    }

    /**
     * « Fermer » on a failure, « Plus tard » on « Autoriser l’installation »: the banner goes. The update is offered
     * again at the next launch or the next manual check.
     */
    fun dismiss() {
        val s = _state.value
        if (s is UpdateState.Failed || s is UpdateState.UpToDate || s is UpdateState.NeedsPermission) _state.value = UpdateState.Idle
    }

    /** « Annuler » while the APK downloads: the download stops and its file is deleted. */
    fun cancelDownload() {
        if (_state.value !is UpdateState.Downloading) return
        download?.cancel()
        _state.value = UpdateState.Idle
    }

    companion object {
        const val CheckEveryMs = 6 * 3_600_000L
        const val MaxApkBytes = 400L * 1024 * 1024
    }
}

/** Receives the installer's progress: shows the system confirmation when needed, reports the result. */
class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val app = context.applicationContext as? com.allcast.AllcastApplication ?: return
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
            confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        app.updater.onInstallStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
