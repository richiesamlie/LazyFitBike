package com.fitness.zwiftbike.wear

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BroadcastReceiver handling PackageInstaller session callbacks on Wear OS.
 * Launches the system confirmation dialog when STATUS_PENDING_USER_ACTION is emitted.
 */
class WatchInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val launched = runCatching { context.startActivity(confirmIntent) }.isSuccess
                    WatchGithubUpdater.statusFlow.value = if (launched) "Confirm on Watch" else "Prompt failed"
                } else {
                    WatchGithubUpdater.statusFlow.value = "Prompt missing"
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val ver = WatchGithubUpdater.resolveInstalledVersion(context)
                WatchGithubUpdater.statusFlow.value = "Updated ($ver)"
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val suffix = msg?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                WatchGithubUpdater.statusFlow.value = "Install err ($status)$suffix"
            }
        }
    }
}

/**
 * Direct GitHub OTA & Bluetooth PackageInstaller updater for Samsung Galaxy Watch 4 (:wear).
 */
object WatchGithubUpdater {

    const val GITHUB_REPO = "richiesamlie/LazyFitBike"
    const val WATCH_APK_CHANNEL_PATH = "/lazyfitbike/watch_apk_update"
    const val LEGACY_WATCH_APK_CHANNEL_PATH = "/velopulse/watch_apk_update"
    private const val MIN_APK_BYTES = 100_000L
    private const val MAX_APK_BYTES = 50_000_000L

    private val allowedDownloadHosts = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    val statusFlow = MutableStateFlow("OTA Update")
    @Volatile
    var pendingBtApkFile: File? = null
    private val isUpdating = AtomicBoolean(false)

    private val tagRegex = Regex(""""tag_name"\s*:\s*"([^"]+)"""")
    private val downloadUrlRegex = Regex(""""browser_download_url"\s*:\s*"([^"]+\.apk)"""", RegexOption.IGNORE_CASE)

    internal fun isAllowedGithubDownloadUrl(urlStr: String): Boolean {
        val uri = runCatching { URI(urlStr) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host in allowedDownloadHosts
    }

    internal fun hasValidApkZipHeader(file: File): Boolean {
        if (!file.exists() || file.length() !in MIN_APK_BYTES..MAX_APK_BYTES) return false
        return runCatching {
            file.inputStream().use { input ->
                val magic = ByteArray(4)
                if (input.read(magic) < 4) return@use false
                magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    fun resolveInstalledVersion(context: Context): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val vName = info.versionName ?: BuildConfig.VERSION_NAME
            if (vName.startsWith("v")) vName else "v$vName"
        }.getOrDefault("v${BuildConfig.VERSION_NAME}")
    }

    suspend fun downloadLatestWatchApkFromGithub(
        context: Context,
        onStatus: (String) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        if (!isUpdating.compareAndSet(false, true)) {
            onStatus("Update in progress")
            return@withContext null
        }
        try {
            runCatching {
                val priorStatus = statusFlow.value
                onStatus("Checking GitHub...")
                val releaseJson = fetchUrlText("https://api.github.com/repos/$GITHUB_REPO/releases/latest")
                    ?: fetchUrlText("https://api.github.com/repos/$GITHUB_REPO/releases")
                    ?: run {
                        onStatus("No GitHub release")
                        return@withContext null
                    }

                val tag = tagRegex.find(releaseJson)?.groupValues?.getOrNull(1) ?: "latest"
                val installedVer = resolveInstalledVersion(context)
                val allUrls = downloadUrlRegex.findAll(releaseJson).map { it.groupValues[1] }.toList()
                val tagScopedUrls = allUrls.filter { it.contains("/$tag/") }.ifEmpty { allUrls }
                var watchApkUrl: String? = null
                for (url in tagScopedUrls) {
                    val lower = url.lowercase(Locale.US)
                    if ((lower.contains("watch") || lower.contains("wear")) && isAllowedGithubDownloadUrl(url)) {
                        watchApkUrl = url
                        break
                    }
                }

                if (watchApkUrl.isNullOrEmpty()) {
                    onStatus("$tag: No watch APK")
                    return@withContext null
                }

                if (installedVer.removePrefix("v").equals(tag.removePrefix("v"), ignoreCase = true) &&
                    priorStatus != "Up to Date ($installedVer)"
                ) {
                    onStatus("Up to Date ($installedVer)")
                    return@withContext null
                }

                onStatus("DL $tag (0%)")
                val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
                val tmpFile = File(updatesDir, "LazyFitBike-watch.apk.tmp")
                val outFile = File(updatesDir, "LazyFitBike-watch.apk")
                if (tmpFile.exists()) tmpFile.delete()

                var currentUrl: String = watchApkUrl ?: return@withContext null
                var redirects = 0
                var conn: HttpURLConnection? = null
                try {
                    while (true) {
                        if (!isAllowedGithubDownloadUrl(currentUrl)) {
                            onStatus("Blocked URL host")
                            return@withContext null
                        }
                        val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = false
                            connectTimeout = 12000
                            readTimeout = 15000
                            setRequestProperty("User-Agent", "LazyFitBike-WatchUpdater/${BuildConfig.VERSION_NAME}")
                        }
                        val code = nextConn.responseCode
                        if (code in 300..399 && redirects < 5) {
                            val loc = nextConn.getHeaderField("Location")
                            nextConn.disconnect()
                            if (loc.isNullOrBlank()) {
                                onStatus("Redirect invalid")
                                return@withContext null
                            }
                            currentUrl = URI(currentUrl).resolve(loc).toString()
                            redirects++
                        } else {
                            conn = nextConn
                            break
                        }
                    }

                    val activeConn = conn ?: return@withContext null
                    if (activeConn.responseCode !in 200..299) {
                        onStatus("HTTP ${activeConn.responseCode}")
                        return@withContext null
                    }

                    val total = activeConn.contentLengthLong
                    if (total > MAX_APK_BYTES) {
                        onStatus("APK too large")
                        return@withContext null
                    }

                    var downloaded = 0L
                    var lastReportedPct = -1
                    activeConn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(8192)
                            var read: Int
                            while (input.read(buf).also { read = it } != -1) {
                                downloaded += read
                                if (downloaded > MAX_APK_BYTES) {
                                    throw IllegalStateException("APK exceeds max size")
                                }
                                output.write(buf, 0, read)
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onStatus("DL $tag ($pct%)")
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    if (total > 0L && downloaded != total) {
                        tmpFile.delete()
                        onStatus("Download incomplete")
                        return@withContext null
                    }
                    if (!hasValidApkZipHeader(tmpFile)) {
                        tmpFile.delete()
                        onStatus("Invalid APK file")
                        return@withContext null
                    }
                    if (outFile.exists()) outFile.delete()
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
                    onStatus("Ready: $tag")
                    outFile
                } finally {
                    conn?.disconnect()
                }
            }.getOrElse {
                onStatus("Offline / Use Phone BT")
                null
            }
        } finally {
            isUpdating.set(false)
        }
    }

    private fun fetchUrlText(urlStr: String): String? {
        if (!isAllowedGithubDownloadUrl(urlStr)) return null
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "LazyFitBike-WatchUpdater/${BuildConfig.VERSION_NAME}")
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun promptInstallWatchApk(context: Context, apkFile: File): String {
        val valid = withContext(Dispatchers.IO) { hasValidApkZipHeader(apkFile) }
        if (!valid) {
            return "Watch APK invalid"
        }
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            val settingsOpened = runCatching {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(settingsIntent)
            }.isSuccess
            if (settingsOpened) {
                return "Allow Unknown Apps"
            }
        }

        // Primary Method: Android PackageInstaller.Session API on IO dispatcher
        val sessionCommitted = withContext(Dispatchers.IO) {
            runCatching {
                val installer = pm.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                val sessionId = installer.createSession(params)
                try {
                    installer.openSession(sessionId).use { session ->
                        apkFile.inputStream().use { input ->
                            session.openWrite("LazyFitBike-watch.apk", 0, apkFile.length()).use { out ->
                                input.copyTo(out)
                                session.fsync(out)
                            }
                        }
                        val callbackIntent = Intent(context, WatchInstallReceiver::class.java)
                        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                        } else {
                            PendingIntent.FLAG_UPDATE_CURRENT
                        }
                        val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
                        session.commit(pendingIntent.intentSender)
                    }
                } catch (e: Throwable) {
                    runCatching { installer.abandonSession(sessionId) }
                    throw e
                }
            }.isSuccess
        }

        if (sessionCommitted) {
            return "Installing Update..."
        }

        // Fallback Method: Standard ACTION_VIEW package archive intent via FileProvider
        val fallbackLaunched = runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.wear.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
        }.isSuccess

        return if (fallbackLaunched) "Installing Update..." else "Install error"
    }
}
