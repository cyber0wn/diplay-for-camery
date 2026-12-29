import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Source validation builds never bundle the private runtime identity, even on developer machines.
// Normal local/release builds still require it; opt in explicitly only for source verification.
val sourceOnlyBuild = providers.gradleProperty("diplaySourceOnly").map { it.toBooleanStrict() }.getOrElse(false)
val requestedUpdateChannel = providers.gradleProperty("diplayUpdateChannel").orNull
    ?: providers.environmentVariable("DIPLAY_UPDATE_CHANNEL").orNull
require(requestedUpdateChannel == null || requestedUpdateChannel in setOf("stable", "beta")) {
    "diplayUpdateChannel must be stable or beta"
}
fun updateChannelFor(buildType: String): String =
    requestedUpdateChannel ?: if (buildType == "debug") "beta" else "stable"

// Beta artifacts carry it in the version name itself; an official release stays unsuffixed.
fun versionSuffixFor(buildType: String): String? =
    if (updateChannelFor(buildType) == "beta") "-beta" else null

// Local builds bundle the project-local identity by default. Keep it outside Git.
// DIPLAY_AUTH_ASSETS_DIR can explicitly select a different runtime identity directory.
val localAuthenticationAssets = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR")
    .getOrElse(rootProject.file(".private/runtime-assets").absolutePath)
    .let { file(it).canonicalFile }

android {
    namespace = "com.shilapi.xcertplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
//        applicationId = "com.shihab.diplay"
        applicationId = "com.gtmc.app.fengyunyx.b819"
        minSdk = 23
        targetSdk = 37
        versionCode = 7001
        versionName = "DiPlay凯美瑞A导航适配版_0.7.0-CamryPro"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // Only the shipped Chinese UI is packaged; dependency translations are stripped too.
    androidResources {
        localeFilters += listOf("en", "zh-rCN")
    }

    // PQC attribute tables are never used (MFi needs ECDSA/ECDH only) and cost ~1.2 MB.
    packaging {
        resources {
            excludes += "org/bouncycastle/pqc/**"
        }
    }


    if (!sourceOnlyBuild) sourceSets.getByName("main").assets.directories.add(localAuthenticationAssets.absolutePath)

    buildTypes {
        debug {
            manifestPlaceholders["updateChannel"] = updateChannelFor("debug")
            versionNameSuffix = versionSuffixFor("debug")
        }
        release {
            manifestPlaceholders["updateChannel"] = updateChannelFor("release")
            versionNameSuffix = versionSuffixFor("release")
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(project(":common"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.app.projected)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Only the two expected files from the selected runtime identity directory are allowed.
val credentialAssets = files(android.sourceSets.flatMap { source ->
    source.assets.directories.map { directory ->
        fileTree(directory) {
            include("**/offline-mfi/**", "**/*.pk8", "**/*.p7b", "**/*.key",
                "**/*.pem", "**/*.p12", "**/*.pfx", "**/*.jks", "**/*.keystore")
        }
    }
})
val rejectBundledCredentials by tasks.registering {
    group = "verification"
    description = "Reject unexpected credential files in APK assets."
    val filesToCheck = credentialAssets
    val sourceOnly = sourceOnlyBuild
    val allowed = localAuthenticationAssets.let { dir ->
        listOf("identity.pk8", "certificate.p7b").map { dir.resolve("offline-mfi/$it").canonicalFile }.toSet()
    }
    inputs.files(filesToCheck)
    inputs.property("sourceOnlyBuild", sourceOnly)
    doLast {
        check(sourceOnly || allowed.all { it.isFile && it.length() > 0 }) {
            "CarPlay authentication assets are missing or empty. Provision .private/runtime-assets/offline-mfi " +
                "or set DIPLAY_AUTH_ASSETS_DIR."
        }
        val unexpected = filesToCheck.files.filter { sourceOnly || it.canonicalFile !in allowed }
        check(unexpected.isEmpty()) { "Unexpected credential files in APK assets" }
    }
}
tasks.named("preBuild") { dependsOn(rejectBundledCredentials) }

// Retain the standalone task as a compatible alias with an explicit identity check.
val verifyStandaloneAuthentication by tasks.registering {
    group = "verification"
    description = "Require the selected runtime authentication files for a standalone car-test APK."
    val directory = localAuthenticationAssets
    val sourceOnly = sourceOnlyBuild
    doLast {
        check(!sourceOnly) { "Standalone builds cannot use -PdiplaySourceOnly=true" }
        check(listOf("identity.pk8", "certificate.p7b").all {
            directory.resolve("offline-mfi/$it").let { file -> file.isFile && file.length() > 0 }
        }) { "Standalone CarPlay authentication files are missing or empty" }
    }
}
tasks.named("preBuild") { mustRunAfter(verifyStandaloneAuthentication) }
tasks.register("assembleStandaloneDebug") {
    group = "build"
    description = "Build a standalone car-test APK with explicitly provisioned authentication."
    dependsOn(verifyStandaloneAuthentication, "assembleDebug")
}

val releaseMergedManifest = layout.buildDirectory.file(
    "intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml",
)
val adapterReleaseBuildConfig = project(":pioneer-adapter").layout.buildDirectory.file(
    "generated/source/buildConfig/release/com/shilapi/xcertplay/pioneer/BuildConfig.java",
)
abstract class VerifyReleaseDiagnosticsDisabled : DefaultTask() {
    @get:InputFile
    abstract val releaseManifest: RegularFileProperty

    @get:InputFile
    abstract val adapterBuildConfig: RegularFileProperty

    @TaskAction
    fun verify() {
        val manifest = releaseManifest.get().asFile.readText()
        fun requireComponentDisabled(name: String) {
            val index = manifest.indexOf("android:name=\"$name\"")
            check(index >= 0) { "Release manifest is missing $name" }
            val component = manifest.substring(index, minOf(manifest.length, index + 400))
            check(component.contains("android:enabled=\"false\"")) {
                "$name must be disabled in release"
            }
        }
        requireComponentDisabled("com.shilapi.xcertplay.pioneer.PioneerDebugService")
        requireComponentDisabled("com.shilapi.xcertplay.pioneer.PioneerDebugActivity")
        requireComponentDisabled("com.shilapi.xcertplay.pioneer.PioneerUpdateProvider")
        val buildConfig = adapterBuildConfig.get().asFile.readText()
        check(buildConfig.contains("DEBUG_DIAGNOSTICS = false")) {
            "Pioneer diagnostics must be disabled in release"
        }
    }
}

val verifyReleaseDiagnosticsDisabled by tasks.registering(VerifyReleaseDiagnosticsDisabled::class) {
    group = "verification"
    description = "Require release builds to disable all local debugging entry points."
    dependsOn("processReleaseManifest", ":pioneer-adapter:generateReleaseBuildConfig")
    releaseManifest.set(releaseMergedManifest)
    adapterBuildConfig.set(adapterReleaseBuildConfig)
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn(verifyReleaseDiagnosticsDisabled)
}
