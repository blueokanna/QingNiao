package com.blue.qingniao

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Update I/O is independent of the SMS queue and never retains an Activity. */
internal object AppUpdates {
    val executor = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>())
    private data class Release(
        val versionName: String, val versionCode: Long, val buildNumber: Long?,
        val download: AppUpdateManifest.Download, val pageUrl: String, val notes: String,
    ) {
        val size get() = download.size
        val sha256 get() = download.sha256
        fun fields() = mapOf(
            "versionName" to versionName, "versionCode" to versionCode,
            "buildNumber" to buildNumber, "architecture" to download.target.label,
            "size" to size, "pageUrl" to pageUrl, "notes" to notes,
        )
    }
    private var release: Release? = null
    private var phase = "idle"
    private var received = 0L
    private var lastChecked = 0L
    private var failure: String? = null
    private var readyDigest: String? = null
    // The single update executor owns the validated response and its HTTP validator.
    private var latestEtag: String? = null
    private var cachedRelease: Release? = null

    @Synchronized fun snapshot(context: Context): Map<String, Any?> {
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        return mapOf(
            "versionName" to installed.versionName.orEmpty(),
            "versionCode" to installed.longVersionCode,
            "buildNumber" to BuildConfig.FLUTTER_BUILD_NUMBER,
            "phase" to phase, "received" to received, "lastChecked" to lastChecked,
            "error" to failure, "release" to release?.fields(),
            "canInstall" to context.packageManager.canRequestPackageInstalls(),
        )
    }

    fun check(context: Context) {
        val previouslyReady = synchronized(this) {
            if (phase in setOf("checking", "downloading", "verifying")) return
            val ready = phase == "ready"
            phase = "checking"
            failure = null
            ready
        }
        executor.execute {
            try {
                val installed = context.packageManager.getPackageInfo(context.packageName, 0)
                val candidate = fetchLatest()
                synchronized(this) {
                    release = candidate?.takeIf {
                        AppUpdatePolicy.compatibleVersion(installed.longVersionCode, it.versionCode) &&
                            !AppUpdatePolicy.olderRelease(installed.versionName, it.versionName)
                    }
                    phase = when {
                        candidate == null -> "no_release"
                        release == null -> "current"
                        release?.sha256 == readyDigest && readyFile(context).length() == release?.size -> "ready"
                        else -> "available"
                    }
                    lastChecked = System.currentTimeMillis()
                }
            } catch (_: Exception) {
                synchronized(this) { phase = if (previouslyReady) "ready" else "error"; failure = "check_failed" }
            }
        }
    }

    private fun parseRelease(raw: JSONObject): Release? {
        if (raw.optBoolean("draft", true) || raw.optBoolean("prerelease", true)) return null
        val tag = raw.getString("tag_name")
        val assets = raw.getJSONArray("assets")
        require(assets.length() <= 100)
        fun asset(name: String): JSONObject {
            val matches = (0 until assets.length()).map { assets.getJSONObject(it) }
                .filter { it.optString("name") == name }
            require(matches.size == 1) { "Missing or ambiguous release asset" }
            return matches.single()
        }
        val manifestAsset = asset("update.json")
        require(manifestAsset.getLong("size") in 1..AppUpdatePolicy.MAX_METADATA_BYTES.toLong())
        val connection = openAsset(AppUpdateManifest.asset(manifestAsset, tag, "update.json"))
        val manifest = try { readJson(connection, manifestAsset) } finally { connection.disconnect() }
        val version = manifest.getString("versionName")
        require(tag == "v$version")
        val download = AppUpdateManifest.select(manifest, Build.SUPPORTED_ABIS, ::asset)
        val buildNumber = if (manifest.has("buildNumber")) {
            AppUpdateManifest.integer(manifest, "buildNumber").also { require(it in 1..2_100_000_000L) }
        } else null
        return Release(version, AppUpdateManifest.integer(manifest, "versionCode"), buildNumber, download,
            "https://github.com/${AppUpdatePolicy.REPOSITORY}/releases/tag/v$version",
            raw.optString("body").take(12_000))
    }

    fun download(context: Context) {
        val candidate = synchronized(this) {
            if (phase in setOf("checking", "downloading", "verifying", "ready")) return
            val value = release ?: return
            phase = "downloading"
            failure = null
            received = 0
            value
        }
        executor.execute {
            var part: File? = null
            try {
                val downloadFile = File(directory(context), "update.part.apk")
                part = downloadFile
                val digest = MessageDigest.getInstance("SHA-256")
                val started = System.nanoTime()
                openAsset(candidate.download.asset).let { connection ->
                    try {
                        require(connection.responseCode == HttpURLConnection.HTTP_OK)
                        val declared = connection.contentLengthLong
                        require(declared == -1L || declared == candidate.size)
                        connection.inputStream.use { input ->
                            downloadFile.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                var total = 0L
                                while (true) {
                                    check(TimeUnit.NANOSECONDS.toMinutes(System.nanoTime() - started) < 15)
                                    val count = input.read(buffer)
                                    if (count == -1) break
                                    total += count
                                    require(total <= candidate.size)
                                    digest.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                    synchronized(this) { received = total }
                                }
                                require(total == candidate.size)
                                output.fd.sync()
                            }
                        }
                    } finally { connection.disconnect() }
                }
                synchronized(this) { phase = "verifying" }
                require(hex(digest.digest()) == candidate.sha256)
                verifyApk(context, downloadFile, candidate)
                val ready = readyFile(context)
                if (ready.exists()) check(ready.delete())
                check(downloadFile.renameTo(ready))
                synchronized(this) { readyDigest = candidate.sha256; phase = "ready" }
            } catch (_: Exception) {
                part?.delete()
                synchronized(this) { phase = "error"; failure = "download_failed" }
            }
        }
    }

    @Synchronized fun beginInstall(): Boolean {
        if (phase != "ready") return false
        phase = "verifying"
        return true
    }

    @Synchronized fun finishInstallVerification() { phase = "ready" }

    fun invalidateDownload(context: Context) {
        runCatching { readyFile(context).delete() }
        synchronized(this) { readyDigest = null; phase = "error"; failure = "download_failed"; received = 0 }
    }

    /** Re-check the complete private file immediately before granting the installer access. */
    fun verifiedInstallerFile(context: Context): File {
        val candidate = synchronized(this) {
            check(phase == "verifying")
            requireNotNull(release)
        }
        val file = readyFile(context)
        require(file.length() == candidate.size)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        require(hex(digest.digest()) == candidate.sha256)
        verifyApk(context, file, candidate)
        return file
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(context: Context, file: File, candidate: Release) {
        val manager = context.packageManager
        val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val archive = requireNotNull(manager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES))
        require(archive.packageName == context.packageName)
        require(archive.longVersionCode == candidate.versionCode && archive.versionName == candidate.versionName)
        require(AppUpdatePolicy.compatibleVersion(installed.longVersionCode, archive.longVersionCode))
        require(!AppUpdatePolicy.olderRelease(installed.versionName, candidate.versionName))
        val forbiddenFlags = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE or android.content.pm.ApplicationInfo.FLAG_TEST_ONLY
        require((requireNotNull(archive.applicationInfo).flags and forbiddenFlags) == 0)
        val installedSigners = requireNotNull(installed.signingInfo).apkContentsSigners.map { hex(it.toByteArray()) }.toSet()
        val downloadedSigners = requireNotNull(archive.signingInfo).apkContentsSigners.map { hex(it.toByteArray()) }.toSet()
        require(installedSigners.isNotEmpty() && installedSigners == downloadedSigners)
        candidate.download.target.verifyLibraries(file)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun directory(context: Context) = File(context.cacheDir, "app_updates").apply {
        check(isDirectory || mkdirs())
    }
    fun readyFile(context: Context) = File(directory(context), "qingniao-update.apk")

    private fun fetchLatest(): Release? {
        val connection = open(AppUpdatePolicy.LATEST_URL, api = true)
        return try {
            when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> requireNotNull(cachedRelease)
                HttpURLConnection.HTTP_NOT_FOUND -> {
                    latestEtag = null
                    cachedRelease = null
                    null
                }
                else -> {
                    val etag = connection.getHeaderField("ETag")
                    val candidate = parseRelease(readJson(connection))
                    cachedRelease = candidate
                    latestEtag = etag.takeIf { candidate != null }
                    candidate
                }
            }
        } finally { connection.disconnect() }
    }

    private fun readJson(connection: HttpURLConnection, asset: JSONObject? = null): JSONObject {
        require(connection.responseCode == HttpURLConnection.HTTP_OK)
        require(connection.contentLengthLong <= AppUpdatePolicy.MAX_METADATA_BYTES)
        val started = System.nanoTime()
        val bytes = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                check(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 45)
                val count = input.read(buffer)
                if (count == -1) break
                require(bytes.size() + count <= AppUpdatePolicy.MAX_METADATA_BYTES)
                bytes.write(buffer, 0, count)
            }
        }
        if (asset != null) {
            require(bytes.size().toLong() == AppUpdateManifest.integer(asset, "size"))
            if (!asset.isNull("digest")) {
                val sha256 = hex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()))
                require(asset.getString("digest") == "sha256:$sha256")
            }
        }
        return JSONObject(bytes.toString(Charsets.UTF_8.name()))
    }

    // Retry only transport failures. Invalid redirects, manifests and APKs must fail closed.
    private fun openAsset(asset: AppUpdateManifest.Asset): HttpURLConnection {
        val alternate = asset.apiUrl ?: return open(asset.url)
        try {
            val connection = open(asset.url)
            val code = connection.responseCode
            if (code !in 500..599 && code !in setOf(403, 404, 408, 429)) return connection
            connection.disconnect()
        } catch (_: IOException) {
            // The GitHub download host and the release API can have different reachability.
        }
        return open(alternate, binaryApi = true)
    }

    private fun open(initial: String, api: Boolean = false, binaryApi: Boolean = false): HttpURLConnection {
        var url = initial
        repeat(6) { hop ->
            require(when {
                api -> url == AppUpdatePolicy.LATEST_URL
                binaryApi && hop == 0 -> AppUpdatePolicy.assetApiUrl(url)
                else -> AppUpdatePolicy.downloadUrl(url)
            })
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = if (!api && !binaryApi && hop == 0) 8_000 else 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", "Qingniao-Android-Updater")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (api || (binaryApi && hop == 0)) {
                if (api) latestEtag?.let { connection.setRequestProperty("If-None-Match", it) }
                connection.setRequestProperty("Accept", if (api) "application/vnd.github+json" else "application/octet-stream")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            try {
                if (connection.responseCode in setOf(301, 302, 303, 307, 308)) {
                    val next = requireNotNull(connection.getHeaderField("Location"))
                    url = URL(URL(url), next).toExternalForm()
                    connection.disconnect()
                } else return connection
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
        }
        error("Too many redirects")
    }
}
