package com.personal.portraitguard

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
)

/** Checks GitHub Releases for a newer build and installs its APK. Release tags look like v1.2.0 (older ones v1.0.<versionCode>). */
object AppUpdater {
    private const val PROXY_ORIGIN = "https://gh.19890704.xyz"
    private const val PROXY_GITHUB_PREFIX = "$PROXY_ORIGIN/github/"
    private const val REPOSITORY = "https://github.com/tiger-git2022/portrait-guard"
    private const val PROXY_REPOSITORY = "${PROXY_GITHUB_PREFIX}tiger-git2022/portrait-guard"
    private const val UPDATE_MANIFEST_URL = "$REPOSITORY/releases/latest/download/update.json"
    private const val PROXY_MANIFEST_URL = "$PROXY_REPOSITORY/releases/latest/download/update.json"
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/tiger-git2022/portrait-guard/releases/latest"
    private const val PROXY_LATEST_RELEASE_URL = "$PROXY_ORIGIN/api/repos/tiger-git2022/portrait-guard/releases/latest"
    const val AUTO_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
    private const val PROXY_MIN_SPEED_BYTES_PER_SEC = 200L * 1024
    private const val PROXY_SLOW_WARMUP_SECONDS = 8
    private const val SPEED_WINDOW_SECONDS = 5
    private const val DIRECT_PROBE_TIMEOUT_MS = 10_000
    private const val NORMAL_CONNECT_TIMEOUT_MS = 15_000
    private const val NORMAL_READ_TIMEOUT_MS = 30_000

    private class ProxySlowException(speed: Long) : IOException("Proxy download too slow ($speed B/s)")

    internal fun toDirectGithubUrl(url: String): String? =
        if (url.startsWith(PROXY_GITHUB_PREFIX)) {
            "https://github.com/" + url.removePrefix(PROXY_GITHUB_PREFIX)
        } else {
            null
        }

    internal fun shouldAbortSlowProxy(seconds: Int, speedBytesPerSec: Long): Boolean =
        seconds >= PROXY_SLOW_WARMUP_SECONDS && speedBytesPerSec < PROXY_MIN_SPEED_BYTES_PER_SEC

    fun currentVersionCode(context: Context): Int =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)).toInt()

    fun currentVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /**
     * Reads update.json, which the release workflow attaches to every release and which is served like any release
     * download. api.github.com allows 60 requests an hour per IP without login, and shared mobile-network IPs often
     * use them up (HTTP 403). Releases from before the manifest existed fall back to the API.
     */
    suspend fun fetchLatest(): ReleaseInfo = withContext(Dispatchers.IO) {
        try {
            fetchManifest(PROXY_MANIFEST_URL, PROXY_REPOSITORY) ?: fetchFromApi(PROXY_LATEST_RELEASE_URL, useProxy = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            fetchManifest(UPDATE_MANIFEST_URL, REPOSITORY) ?: fetchFromApi(LATEST_RELEASE_URL, useProxy = false)
        }
    }

    private fun fetchManifest(manifestUrl: String, repository: String): ReleaseInfo? {
        val connection = open(manifestUrl, "application/json")
        return connection.use {
            when (val code = it.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> null
                HttpURLConnection.HTTP_OK -> parseManifest(it.inputStream.bufferedReader().use { r -> r.readText() }, repository)
                else -> throw IOException("服务器返回 HTTP $code")
            }
        }
    }

    /** update.json: {"tag_name", "body", "apk": {"name", "size", "sha256"}}, written by the release workflow. */
    private fun parseManifest(body: String, repository: String = REPOSITORY): ReleaseInfo {
        val json = JSONObject(body)
        val tag = json.getString("tag_name")
        val apk = json.getJSONObject("apk")
        return ReleaseInfo(
            versionCode = versionCodeOf(tag),
            versionName = tag.removePrefix("v"),
            notes = json.stringOrNull("body").orEmpty().trim(),
            apkUrl = "$repository/releases/download/$tag/${apk.getString("name")}",
            apkSize = apk.optLong("size", -1L),
            sha256 = apk.stringOrNull("sha256")?.lowercase()?.takeIf { it.length == 64 },
        )
    }

    /**
     * The versionCode of release [tag]. Old releases were "v1.0.<versionCode>" (the CI run); newer ones are
     * "vX.Y.Z" with versionCode X * 10000000 + Y * 10000 + Z (see the release workflow), so 1.2.0 = 10020000 comes
     * after every old one.
     */
    internal fun versionCodeOf(tag: String): Int {
        val match = Regex("""^v?(\d{1,2})\.(\d{1,3})\.(\d{1,4})$""").matchEntire(tag.trim())
            ?: throw IOException("无法从标签 $tag 解析版本号")
        val (major, minor, patch) = match.destructured.toList().map(String::toInt)
        return if (major == 1 && minor == 0) patch else major * 10_000_000 + minor * 10_000 + patch
    }

    private fun fetchFromApi(apiUrl: String, useProxy: Boolean): ReleaseInfo {
        val json = connect(apiUrl, "application/vnd.github+json").use { connection ->
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        }
        val tag = json.getString("tag_name")
        val versionCode = versionCodeOf(tag)
        val assets = json.getJSONArray("assets")
        val apk = (0 until assets.length()).map(assets::getJSONObject)
            .firstOrNull { it.getString("name").endsWith(".apk", ignoreCase = true) }
            ?: throw IOException("最新发布中没有 APK 文件")
        val rawUrl = apk.getString("browser_download_url")
        val apkUrl = if (useProxy && rawUrl.startsWith("https://github.com/")) {
            PROXY_GITHUB_PREFIX + rawUrl.removePrefix("https://github.com/")
        } else {
            rawUrl
        }
        return ReleaseInfo(
            versionCode = versionCode,
            versionName = tag.removePrefix("v"),
            notes = json.stringOrNull("body").orEmpty().trim(),
            apkUrl = apkUrl,
            apkSize = apk.optLong("size", -1L),
            sha256 = apk.stringOrNull("digest")?.removePrefix("sha256:")?.takeIf { it.length == 64 },
        )
    }

    /** Downloads the APK into cache/updates, reporting progress in 0..1 (null when the size is unknown). */
    suspend fun download(context: Context, release: ReleaseInfo, onProgress: (Float?) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply {
                deleteRecursively()
                mkdirs()
            }
            val file = File(dir, "PortraitGuard-${release.versionName}.apk")
            try {
                val directUrl = toDirectGithubUrl(release.apkUrl)
                if (directUrl == null) {
                    downloadToFile(release, release.apkUrl, file, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
                } else {
                    try {
                        downloadToFile(release, release.apkUrl, file, abortIfSlowProxy = true, directProbe = false, onProgress = onProgress)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: ProxySlowException) {
                        // Keep already-downloaded bytes and resume from GitHub directly; if GitHub is unreachable (no VPN),
                        // return to the proxy without the slow-proxy speed floor so the download still finishes.
                        try {
                            downloadToFile(release, directUrl, file, abortIfSlowProxy = false, directProbe = true, onProgress = onProgress)
                        } catch (directError: CancellationException) {
                            throw directError
                        } catch (_: Exception) {
                            ensureActive()
                            downloadToFile(release, release.apkUrl, file, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
                        }
                    } catch (_: Exception) {
                        ensureActive()
                        file.delete()
                        onProgress(null)
                        downloadToFile(release, directUrl, file, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
                    }
                }

                if (release.apkSize > 0 && file.length() != release.apkSize) {
                    throw IOException("下载不完整，请重试")
                }
                if (release.sha256 != null) {
                    val actualSha256 = sha256Hex(file)
                    if (!release.sha256.equals(actualSha256, ignoreCase = true)) {
                        throw IOException("安装包校验失败，请重试")
                    }
                }
                val archive = context.packageManager.getPackageArchiveInfo(file.path, 0)
                if (archive?.packageName != context.packageName) {
                    throw IOException("下载的文件不是有效的安装包")
                }
                file
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
        }

    private suspend fun downloadToFile(
        release: ReleaseInfo,
        apkUrl: String,
        file: File,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
        onProgress: (Float?) -> Unit,
    ) {
        var retriedAfterRangeError = false
        while (true) {
            val saved = if (file.isFile) file.length() else 0L
            val retryFromStart = downloadOnce(
                release = release,
                apkUrl = apkUrl,
                file = file,
                saved = saved,
                abortIfSlowProxy = abortIfSlowProxy,
                directProbe = directProbe,
                onProgress = onProgress,
            )
            if (!retryFromStart) return
            if (retriedAfterRangeError) throw IOException("服务器返回 HTTP 416")
            retriedAfterRangeError = true
            file.delete()
            onProgress(null)
        }
    }

    private suspend fun downloadOnce(
        release: ReleaseInfo,
        apkUrl: String,
        file: File,
        saved: Long,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
        onProgress: (Float?) -> Unit,
    ): Boolean = coroutineScope {
        val bytesThisAttempt = AtomicLong(0L)
        val abortedForSlowProxy = AtomicBoolean(false)
        val slowAbortSpeed = AtomicLong(0L)
        val activeConnRef = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause != null) runCatching { activeConnRef.get()?.disconnect() }
        }
        val slowWatchdog = if (abortIfSlowProxy) {
            launch {
                val samples = ArrayDeque<Long>()
                var seconds = 0
                while (true) {
                    delay(1_000L)
                    seconds++
                    samples.addLast(bytesThisAttempt.get())
                    if (samples.size > SPEED_WINDOW_SECONDS + 1) samples.removeFirst()
                    if (samples.size <= SPEED_WINDOW_SECONDS) continue
                    val speed = (samples.last() - samples.first()) / SPEED_WINDOW_SECONDS
                    if (shouldAbortSlowProxy(seconds, speed)) {
                        slowAbortSpeed.set(speed)
                        abortedForSlowProxy.set(true)
                        runCatching { activeConnRef.get()?.disconnect() }
                        break
                    }
                }
            }
        } else {
            null
        }

        val connectTimeoutMs = if (directProbe) DIRECT_PROBE_TIMEOUT_MS else NORMAL_CONNECT_TIMEOUT_MS
        val readTimeoutMs = if (directProbe) DIRECT_PROBE_TIMEOUT_MS else NORMAL_READ_TIMEOUT_MS

        try {
            var currentUrl = URL(apkUrl)
            var connection = open(currentUrl.toString(), "application/octet-stream", connectTimeoutMs, readTimeoutMs)
            activeConnRef.set(connection)
            var redirects = 0
            val code: Int
            while (true) {
                ensureActive()
                if (saved > 0) connection.setRequestProperty("Range", "bytes=$saved-")
                val status = connection.responseCode
                if (status in 300..399 && redirects < 5) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("服务器返回 HTTP $status")
                    connection.disconnect()
                    currentUrl = URL(currentUrl, location)
                    connection = open(currentUrl.toString(), "application/octet-stream", connectTimeoutMs, readTimeoutMs)
                    activeConnRef.set(connection)
                    redirects++
                    continue
                }
                code = status
                break
            }

            if (code == 416 && saved > 0) return@coroutineScope true
            val append = saved > 0 && code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !append) {
                throw IOException("服务器返回 HTTP $code")
            }

            val startOffset = if (append) saved else 0L
            val bodyLength = connection.contentLengthLong
            val total = if (bodyLength > 0) startOffset + bodyLength else release.apkSize
            var lastPercent = -1
            if (startOffset == 0L) onProgress(null)
            connection.inputStream.use { input ->
                FileOutputStream(file, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        val received = bytesThisAttempt.addAndGet(read.toLong())
                        val downloaded = startOffset + received
                        if (total > 0) {
                            val percent = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(downloaded.toFloat() / total)
                            }
                        }
                    }
                }
            }
            if (bodyLength > 0 && bytesThisAttempt.get() != bodyLength) {
                if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                throw IOException("下载不完整，请重试")
            }
            false
        } catch (e: IOException) {
            ensureActive()
            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
            throw e
        } finally {
            slowWatchdog?.cancel()
            cancelHandle.dispose()
            runCatching { activeConnRef.get()?.disconnect() }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun canInstallPackages(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
        )
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    }

    private fun open(
        url: String,
        accept: String,
        connectTimeoutMs: Int = NORMAL_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = NORMAL_READ_TIMEOUT_MS,
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "PortraitGuard-Updater")
        }

    private fun connect(url: String, accept: String): HttpURLConnection {
        val connection = open(url, accept)
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            val rateLimited = (code == 403 || code == 429) && connection.getHeaderField("x-ratelimit-remaining") == "0"
            connection.disconnect()
            throw IOException(
                when {
                    code == HttpURLConnection.HTTP_NOT_FOUND -> "暂无已发布的版本"
                    rateLimited -> "GitHub 访问次数已用完（同一网络每小时 60 次），请过一会儿再试"
                    else -> "服务器返回 HTTP $code"
                },
            )
        }
        return connection
    }

    private inline fun <T> HttpURLConnection.use(block: (HttpURLConnection) -> T): T =
        try {
            block(this)
        } finally {
            disconnect()
        }

    private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key)
}
