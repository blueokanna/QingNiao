package com.blue.qingniao

import org.json.JSONObject

/** The top level stays readable by clients that only know the universal APK. */
internal object AppUpdateManifest {
    data class Asset(val url: String, val id: Long?) {
        val apiUrl: String? get() = id?.let {
            "https://api.github.com/repos/${AppUpdatePolicy.REPOSITORY}/releases/assets/$it"
        }
    }

    data class Download(val target: UpdatePackage, val size: Long, val sha256: String, val asset: Asset)

    fun asset(item: JSONObject, tag: String, name: String): Asset {
        val url = item.getString("browser_download_url")
        require(AppUpdatePolicy.releaseAsset(url, tag, name))
        // Build the alternate endpoint from the release's asset ID, never a URL in update.json.
        val id = if (item.has("id")) integer(item, "id").also { require(it > 0) } else null
        return Asset(url, id)
    }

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
            if (!attached.isNull("digest")) require(attached.getString("digest") == "sha256:$sha256")
            return Download(target, size, sha256, AppUpdateManifest.asset(attached, "v$version", target.fileName))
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
