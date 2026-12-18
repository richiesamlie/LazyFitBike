package com.fitness.zwiftbike

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

data class GithubReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val publishedAt: String,
    val phoneApkUrl: String?,
    val watchApkUrl: String?,
    val htmlUrl: String,
    val phoneApkSha256: String? = null,
    val watchApkSha256: String? = null
)

/**
 * Checks GitHub Releases on richiesamlie/LazyFitBike, downloads minified Phone/Watch APKs,
 * triggers Android system installation, relays Watch APK updates over Bluetooth ChannelClient
 * (waking WearOtaListenerService on the watch), and provides Share Sheet export for ADB sideloaders.
 */
object GithubUpdater {

    const val GITHUB_REPO = "richiesamlie/LazyFitBike"
    const val WATCH_APK_CHANNEL_PATH = "/lazyfitbike/watch_apk_update"

    private val ALLOWED_DOWNLOAD_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val tagRegex = Regex(""""tag_name"\s*:\s*"([^"]+)"""")
    private val nameRegex = Regex(""""name"\s*:\s*"([^"]+)"""")
    private val publishedRegex = Regex(""""published_at"\s*:\s*"([^"]+)"""")
    private val htmlUrlRegex = Regex(""""html_url"\s*:\s*"([^"]+)"""")
    private val downloadUrlRegex = Regex(""""browser_download_url"\s*:\s*"([^"]+\.apk)"""", RegexOption.IGNORE_CASE)
    private val digestRegex = Regex(""""digest"\s*:\s*"sha256:([a-fA-F0-9]{64})"""")

    fun isAllowedGithubDownloadUrl(urlStr: String): Boolean {
        val parsed = runCatching { URI(urlStr.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.US) ?: return false
        return host in ALLOWED_DOWNLOAD_HOSTS
    }

    /**
     * Extracts the first JSON object `{ ... }` from either a single release object or a JSON array.
     */
    private fun extractFirstJsonObject(jsonText: String): String {
        val start = jsonText.indexOf('{')
        if (start < 0) return jsonText
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until jsonText.length) {
            val ch = jsonText[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return jsonText.substring(start, i + 1)
                    }
                }
            }
        }
        return jsonText.substring(start)
    }

    fun parseReleaseJson(jsonText: String): GithubReleaseInfo? {
        val releaseObj = extractFirstJsonObject(jsonText)
        val tag = tagRegex.find(releaseObj)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: return null
        val releaseName = nameRegex.find(releaseObj)?.groupValues?.getOrNull(1) ?: tag
        val publishedAt = publishedRegex.find(releaseObj)?.groupValues?.getOrNull(1) ?: ""
        val htmlUrl = htmlUrlRegex.find(releaseObj)?.groupValues?.getOrNull(1)
            ?.takeIf { isAllowedGithubDownloadUrl(it) }
            ?: "https://github.com/$GITHUB_REPO/releases"

        var phoneUrl: String? = null
        var watchUrl: String? = null
        var phoneSha: String? = null
        var watchSha: String? = null

        val allMatches = downloadUrlRegex.findAll(releaseObj).toList()
        val tagScopedMatches = allMatches.filter { it.groupValues[1].contains("/$tag/") }
            .ifEmpty { allMatches }

        for (match in tagScopedMatches) {
            val url = match.groupValues[1]
            if (!isAllowedGithubDownloadUrl(url)) continue
            val lower = url.lowercase(Locale.US)
            val contextSliceStart = (match.range.first - 300).coerceAtLeast(0)
            val contextSliceEnd = (match.range.last + 200).coerceAtMost(releaseObj.length)
            val assetContext = releaseObj.substring(contextSliceStart, contextSliceEnd)
            val sha = digestRegex.find(assetContext)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)

            if (lower.contains("watch") || lower.contains("wear")) {
                if (watchUrl == null) {
                    watchUrl = url
                    watchSha = sha
                }
            } else if (lower.contains("phone") || lower.contains("app")) {
                if (phoneUrl == null) {
                    phoneUrl = url
                    phoneSha = sha
                }
            }
        }

        return GithubReleaseInfo(
            tagName = tag,
            releaseName = releaseName,
            publishedAt = publishedAt,
            phoneApkUrl = phoneUrl,
            watchApkUrl = watchUrl,
            htmlUrl = htmlUrl,
            phoneApkSha256 = phoneSha,
            watchApkSha256 = watchSha
        )
    }

    suspend fun fetchLatestRelease(): GithubReleaseInfo? = withContext(Dispatchers.IO) {
        val latestUrl = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
        val listUrl = "https://api.github.com/repos/$GITHUB_REPO/releases"

        fetchUrlText(latestUrl)?.let { parseReleaseJson(it) }
            ?: fetchUrlText(listUrl)?.let { parseReleaseJson(it) }
    }

    private fun fetchUrlText(urlStr: String): String? {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "LazyFitBike-Updater/${BuildConfig.VERSION_NAME}")
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    runCatching { conn.errorStream?.close() }
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    suspend fun downloadApkToFile(
        context: Context,
        apkUrl: String,
        targetFileName: String,
        expectedSha256: String? = null,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        if (!isAllowedGithubDownloadUrl(apkUrl)) return@withContext null
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeName = targetFileName.replace(Regex("""[^a-zA-Z0-9._\-]"""), "_")
        val outFile = File(updatesDir, safeName)
        val tmpFile = File(updatesDir, "$safeName.tmp")

        runCatching {
            var currentUrl = apkUrl
            var redirects = 0
            var activeConn: HttpURLConnection? = null

            try {
                while (true) {
                    if (!isAllowedGithubDownloadUrl(currentUrl)) return@withContext null
                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 12000
                        readTimeout = 15000
                        setRequestProperty("User-Agent", "LazyFitBike-Updater/${BuildConfig.VERSION_NAME}")
                    }
                    val code = conn.responseCode
                    if (code in 300..399 && redirects < 5) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (loc.isNullOrBlank()) return@withContext null
                        currentUrl = URL(URL(currentUrl), loc).toString()
                        redirects++
                    } else {
                        activeConn = conn
                        break
                    }
                }

                val conn = activeConn ?: return@withContext null
                if (conn.responseCode !in 200..299) return@withContext null
                val totalBytes = conn.contentLengthLong
                var downloadedBytes = 0L
                var lastReportedPct = -1
                val digest = MessageDigest.getInstance("SHA-256")

                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloadedBytes += read
                            if (totalBytes > 0L) {
                                val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (downloadedBytes <= 4L || (totalBytes > 0L && downloadedBytes != totalBytes)) {
                    tmpFile.delete()
                    return@withContext null
                }

                // Verify APK (ZIP) magic header PK\x03\x04
                val header = ByteArray(4)
                val headerRead = tmpFile.inputStream().use { it.read(header) }
                if (headerRead < 4 ||
                    header[0] != 0x50.toByte() ||
                    header[1] != 0x4B.toByte() ||
                    header[2] != 0x03.toByte() ||
                    header[3] != 0x04.toByte()
                ) {
                    tmpFile.delete()
                    return@withContext null
                }

                if (!expectedSha256.isNullOrBlank()) {
                    val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualHex.equals(expectedSha256.trim(), ignoreCase = true)) {
                        tmpFile.delete()
                        return@withContext null
                    }
                }

                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }

                onProgress(100)
                outFile
            } finally {
                activeConn?.disconnect()
            }
        }.getOrElse {
            tmpFile.delete()
            null
        }
    }

    fun promptInstallApk(context: Context, apkFile: File): String {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return "Downloaded APK file is empty or missing."
        }
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return "Grant 'Install unknown apps' permission, then tap Install again."
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return "Launched Android Package Installer for ${apkFile.name}."
    }

    fun shareWatchApkFile(context: Context, watchApkFile: File): String {
        if (!watchApkFile.exists() || watchApkFile.length() == 0L) {
            return "Download Watch APK first before sharing."
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            watchApkFile
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, "LazyFitBike-watch.apk")
            clipData = android.content.ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, "Send Watch APK (Bugjaeger / Wear Installer 2)").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        return "Opened Share Sheet for ${watchApkFile.name}."
    }

    suspend fun pushWatchApkOverBluetooth(
        context: Context,
        watchApkFile: File
    ): String = withContext(Dispatchers.IO) {
        if (!watchApkFile.exists() || watchApkFile.length() == 0L) {
            return@withContext "Watch APK file is missing or empty."
        }
        runCatching {
            val appContext = context.applicationContext
            val nodes = withTimeoutOrNull(5000L) {
                Wearable.getNodeClient(appContext).connectedNodes.await()
            }.orEmpty()

            if (nodes.isEmpty()) {
                return@withContext "No Bluetooth watch node found. Ensure your Galaxy Watch 4 is connected via Galaxy Wearable, or tap the OTA pill directly on your watch over Wi-Fi."
            }

            val messageClient = Wearable.getMessageClient(appContext)
            val channelClient = Wearable.getChannelClient(appContext)
            var deliveredCount = 0

            for (node in nodes) {
                // Wake up WearOtaListenerService on the watch first
                runCatching {
                    withTimeoutOrNull(3000L) {
                        messageClient.sendMessage(node.id, "/lazyfitbike/ping", "ota".toByteArray(Charsets.UTF_8)).await()
                    }
                }
                val channel = withTimeoutOrNull(8000L) {
                    channelClient.openChannel(node.id, WATCH_APK_CHANNEL_PATH).await()
                }
                if (channel != null) {
                    try {
                        val sent = withTimeoutOrNull(30000L) {
                            channelClient.sendFile(channel, Uri.fromFile(watchApkFile)).await()
                            true
                        } == true
                        if (sent) {
                            deliveredCount++
                        }
                    } finally {
                        runCatching { channelClient.close(channel).await() }
                    }
                }
            }

            val sizeMb = String.format(Locale.US, "%.1f MB", watchApkFile.length() / (1024.0 * 1024.0))
            if (deliveredCount > 0) {
                "Sent ${watchApkFile.name} ($sizeMb) over Bluetooth to $deliveredCount Watch(es). Check your watch screen to confirm update."
            } else {
                "Watch did not complete Bluetooth file transfer. Open LazyFitBike on your watch and tap the OTA button (or tap 'Share Watch APK' below for ADB)."
            }
        }.getOrElse { err ->
            "Bluetooth relay error: ${err.message ?: "Unknown"}. Open LazyFitBike on your watch and tap the OTA button."
        }
    }
}
