package com.blue.qingniao

import org.json.JSONObject

/** The top level stays readable by clients that only know the universal APK. */
internal object AppUpdateManifest {
    data class Download(val target: UpdatePackage, val size: Long, val sha256: String, val url: String)

    fun integer(value: JSONObject, key: String): Long = when (val number = value.get(key)) {
        is Int -> number.toLong()
        is Long -> number
        else -> throw IllegalArgumentException("Expected integer $key")
    }

    fun select(manifest: JSONObject, supportedAbis: Array<String>, asset: (String) -> JSONObject): Download {
        require(integer(manifest, "schemaVersion") == 1L)
        val version = manifest.getString("versionName")
        require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
        require(integer(manifest, "versionCode") in 1..2_100_000_000L)
        fun resolve(target: UpdatePackage, entry: JSONObject): Download {
            require(entry.getString("apkName") == target.fileName)
            val size = integer(entry, "size")
            require(size in 1..AppUpdatePolicy.MAX_APK_BYTES)
            val sha256 = entry.getString("sha256")
            require(AppUpdatePolicy.validDigest(sha256))
            val attached = asset(target.fileName)
            require(integer(attached, "size") == size)
            val url = attached.getString("browser_download_url")
            require(AppUpdatePolicy.releaseAsset(url, "v$version", target.fileName))
            return Download(target, size, sha256, url)
        }
        val universal = resolve(UpdatePackage.UNIVERSAL, manifest)
        val preferred = UpdatePackage.preferred(supportedAbis)
        val abi = preferred.abi ?: return universal
        if (!manifest.has("variants")) return universal
        val variants = manifest.getJSONObject("variants")
        if (!variants.has(abi)) return universal
        // A broken advertised variant must fail verification, even if the universal is valid.
        return resolve(preferred, variants.getJSONObject(abi))
    }
}
