plugins {
    id("com.android.application")
    id("dev.flutter.flutter-gradle-plugin")
}

val benchmarkBuild = providers.gradleProperty("qingniaoBenchmark").orNull == "true"
val releaseCredentials = listOf(
    "QINGNIAO_KEYSTORE_PATH", "QINGNIAO_STORE_PASSWORD",
    "QINGNIAO_KEY_ALIAS", "QINGNIAO_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it).orNull }
val hasReleaseCredentials = releaseCredentials.values.all { !it.isNullOrBlank() }
val verifyReleaseSigning by tasks.registering {
    doLast {
        check(!benchmarkBuild) { "Benchmark builds cannot be production releases." }
        check(hasReleaseCredentials) { "Release signing requires QINGNIAO_KEYSTORE_PATH, QINGNIAO_STORE_PASSWORD, QINGNIAO_KEY_ALIAS and QINGNIAO_KEY_PASSWORD." }
        check(file(releaseCredentials.getValue("QINGNIAO_KEYSTORE_PATH")!!).isFile) { "Release keystore does not exist." }
    }
}
tasks.configureEach {
    if (name in setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle", "assembleRelease", "bundleRelease")) {
        dependsOn(verifyReleaseSigning)
    }
}

android {
    namespace = "com.blue.qingniao"
    compileSdk = 36
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = if (benchmarkBuild) "com.blue.qingniao.benchmark" else "com.blue.qingniao"
        minSdk = 31
        targetSdk = flutter.targetSdkVersion
        versionCode = providers.gradleProperty("qingniao.versionCode").get().toInt()
        versionName = flutter.versionName
        buildConfigField("int", "FLUTTER_BUILD_NUMBER", flutter.versionCode.toString())
    }

    buildFeatures { buildConfig = true }

    // AGP's universal split includes transitive x86 libraries even though Flutter has no x86 release engine.
    packaging { jniLibs.excludes += "**/x86/*.so" }

    signingConfigs {
        if (hasReleaseCredentials) {
            create("production") {
                storeFile = file(releaseCredentials.getValue("QINGNIAO_KEYSTORE_PATH")!!)
                storePassword = releaseCredentials.getValue("QINGNIAO_STORE_PASSWORD")
                keyAlias = releaseCredentials.getValue("QINGNIAO_KEY_ALIAS")
                keyPassword = releaseCredentials.getValue("QINGNIAO_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (hasReleaseCredentials) signingConfigs.getByName("production") else null
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

// Let AGP sign all standalone APKs in the same invocation, including the legacy universal download.
androidComponents.finalizeDsl { extension ->
    if (extension.splits.abi.isEnable) extension.splits.abi.isUniversalApk = true
}

flutter {
    source = "../.."
}

dependencies {
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    implementation("com.klinkerapps:android-smsmms:5.2.6") { isTransitive = false }
    implementation("com.klinkerapps:logger:1.0.3")
}
