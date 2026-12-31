package com.blue.qingniao

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [32], application = Application::class)
class AppUpdateManifestTest {
    private val root = "https://github.com/blueokanna/QingNiao/releases/download/v0.1.4/"
    private fun item(target: UpdatePackage) = JSONObject().put("apkName", target.fileName)
        .put("sha256", ("a" + target.ordinal).repeat(32)).put("size", 100 + target.ordinal)

    private fun manifest() = item(UpdatePackage.UNIVERSAL)
        .put("versionName", "0.1.4").put("versionCode", 4012).put("schemaVersion", 1)
        .put("buildNumber", 1).put("variants", JSONObject()
            .put("armeabi-v7a", item(UpdatePackage.ARMV7))
            .put("arm64-v8a", item(UpdatePackage.ARMV8)))

    private fun asset(name: String) = JSONObject().put("browser_download_url", root + name)
        .put("size", 100 + UpdatePackage.entries.single { it.fileName == name }.ordinal)

    @Test fun prefersPrimaryAbiAndUsesMatchingDigestSizeAndUrl() {
        for ((abis, expected) in listOf(
            arrayOf("arm64-v8a", "armeabi-v7a") to UpdatePackage.ARMV8,
            arrayOf("armeabi-v7a") to UpdatePackage.ARMV7,
            arrayOf("x86_64", "arm64-v8a") to UpdatePackage.UNIVERSAL,
            emptyArray<String>() to UpdatePackage.UNIVERSAL,
        )) {
            val actual = AppUpdateManifest.select(manifest(), abis, ::asset)
            assertEquals(expected, actual.target)
            assertEquals(root + expected.fileName, actual.url)
            assertEquals(item(expected).getString("sha256"), actual.sha256)
            assertEquals(item(expected).getLong("size"), actual.size)
        }
    }

    @Test fun oldManifestOrMissingPreferredAbiUsesUniversal() {
        val metadata = manifest()
        metadata.getJSONObject("variants").remove("arm64-v8a")
        assertEquals(UpdatePackage.UNIVERSAL, AppUpdateManifest.select(metadata, arrayOf("arm64-v8a"), ::asset).target)
        metadata.remove("variants")
        metadata.remove("buildNumber")
        assertEquals(UpdatePackage.UNIVERSAL, AppUpdateManifest.select(metadata, arrayOf("armeabi-v7a"), ::asset).target)
    }

    @Test fun rejectsReplacedFileOrInvalidVariantWithoutDowngradingChecks() {
        val abis = arrayOf("arm64-v8a")
        for ((field, bad) in listOf("size" to -1, "size" to "102", "size" to 103, "sha256" to "bad",
            "apkName" to "qingniao-armv7.apk", "apkName" to "qingniao-release.apk")) {
            val metadata = manifest()
            metadata.getJSONObject("variants").getJSONObject(abis[0]).put(field, bad)
            assertThrows(IllegalArgumentException::class.java) { AppUpdateManifest.select(metadata, abis, ::asset) }
        }
        for (base in listOf(root.replace("v0.1.4", "v0.1.3"), root.replace("github.com", "github.com.example.org"))) {
            assertThrows(IllegalArgumentException::class.java) {
                AppUpdateManifest.select(manifest(), abis) { name ->
                    if (name == UpdatePackage.ARMV8.fileName) asset(name).put("browser_download_url", base + name) else asset(name)
                }
            }
        }
    }

    @Test fun packageMustContainTheAdvertisedLibrariesAndNoOtherAbis() {
        val apk = File.createTempFile("qingniao-test", ".apk")
        try {
            fun write(vararg abis: String) {
                ZipOutputStream(apk.outputStream()).use { zip ->
                    for (abi in abis) for (lib in listOf("libapp", "libflutter", "librust_lib_qingniao")) {
                        zip.putNextEntry(ZipEntry("lib/$abi/$lib.so"))
                        zip.write(1)
                        zip.closeEntry()
                    }
                }
            }
            write("arm64-v8a")
            UpdatePackage.ARMV8.verifyLibraries(apk)
            assertThrows(IllegalArgumentException::class.java) { UpdatePackage.ARMV7.verifyLibraries(apk) }
            assertThrows(IllegalArgumentException::class.java) { UpdatePackage.UNIVERSAL.verifyLibraries(apk) }
            write("arm64-v8a", "armeabi-v7a", "x86_64")
            UpdatePackage.UNIVERSAL.verifyLibraries(apk)
            assertThrows(IllegalArgumentException::class.java) { UpdatePackage.ARMV8.verifyLibraries(apk) }
        } finally { apk.delete() }
    }
}
