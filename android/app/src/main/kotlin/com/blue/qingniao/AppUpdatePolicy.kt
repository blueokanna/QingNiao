package com.blue.qingniao

import java.io.File
import java.net.URI
import java.util.zip.ZipFile

internal enum class UpdatePackage(val abi: String?, val fileName: String, val label: String) {
    UNIVERSAL(null, "qingniao-release.apk", "Universal"),
    ARMV7("armeabi-v7a", "qingniao-armv7.apk", "ARMv7"),
    ARMV8("arm64-v8a", "qingniao-armv8.apk", "ARMv8");

    companion object {
        // Prefer the first Android ABI. A secondary ARM ABI may be emulated on x86.
        fun preferred(abis: Array<String>): UpdatePackage = when (abis.firstOrNull()) {
            ARMV8.abi -> ARMV8
            ARMV7.abi -> ARMV7
            else -> UNIVERSAL
        }
    }

    fun verifyLibraries(apk: File) {
        val expected = abi?.let { setOf(it) } ?: setOf("armeabi-v7a", "arm64-v8a", "x86_64")
        ZipFile(apk).use { zip ->
            val actual = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.substringAfter("lib/").substringBefore('/') }.toSet()
            require(actual == expected)
            for (arch in expected) {
                for (lib in listOf("libapp.so", "libflutter.so", "librust_lib_qingniao.so")) {
                    require((zip.getEntry("lib/$arch/$lib")?.size ?: 0L) > 0)
                }
            }
        }
    }
}

/** Restricts metadata and download redirects to the project's GitHub release infrastructure. */
internal object AppUpdatePolicy {
    const val REPOSITORY = "blueokanna/QingNiao"
    const val LATEST_URL = "https://api.github.com/repos/$REPOSITORY/releases/latest"
    const val MAX_APK_BYTES = 256L * 1024 * 1024
    const val MAX_METADATA_BYTES = 1024 * 1024

    private val assetPath = Regex("/(?i:$REPOSITORY)/releases/download/(v[0-9]+\\.[0-9]+\\.[0-9]+)/([^/]+)")
    private val assetNames = UpdatePackage.entries.map { it.fileName } + "update.json"

    fun assetApiUrl(raw: String) = raw.matches(
        Regex("https://api\\.github\\.com/repos/$REPOSITORY/releases/assets/[1-9][0-9]*"),
    )

    fun releaseAsset(raw: String, tag: String? = null, name: String? = null): Boolean = runCatching {
        val uri = URI(raw)
        val match = assetPath.matchEntire(uri.rawPath) ?: return false
        secure(uri) && uri.host == "github.com" && match.groupValues[2] in assetNames &&
            (tag == null || match.groupValues[1] == tag) &&
            (name == null || match.groupValues[2] == name) &&
            uri.rawQuery == null && uri.rawFragment == null
    }.getOrDefault(false)

    fun downloadUrl(raw: String): Boolean = runCatching {
        val uri = URI(raw)
        secure(uri) && (releaseAsset(raw) || uri.host in setOf(
            "release-assets.githubusercontent.com", "objects.githubusercontent.com",
        ))
    }.getOrDefault(false)

    private fun secure(uri: URI) = uri.scheme == "https" && uri.userInfo == null &&
        (uri.port == -1 || uri.port == 443)

    fun validDigest(value: String) = value.matches(Regex("[a-f0-9]{64}"))

    fun compatibleVersion(installed: Long, candidate: Long) =
        candidate > installed && candidate <= 2_100_000_000L

    // CI and local builds can have different code sequences. Do not offer an
    // older release on startup just because CI assigned it a larger code.
    fun olderRelease(installedName: String?, candidateName: String): Boolean {
        val current = installedName?.split('.') ?: return false
        val next = candidateName.split('.')
        if (current.size != 3 || next.size != 3) return false
        for (i in current.indices) {
            val a = current[i].toLongOrNull() ?: return false
            val b = next[i].toLongOrNull() ?: return false
            if (a != b) return b < a
        }
        return false
    }
}
