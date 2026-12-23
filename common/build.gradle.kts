import javax.inject.Inject
import java.net.URI

plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.compose)
}

apply(from = rootProject.file("gradle/analytics.gradle"))

// gradle/analytics.gradle decided whether the Umeng SDK belongs in this build; the tracker the rest
// of the app calls is picked from src/umeng or src/noUmeng accordingly.
val umengAnalytics: Boolean = extra["diplayAnalyticsUmeng"] as Boolean
val officialSigningCertSha256 = providers.gradleProperty("diplayOfficialCertSha256")
    .orElse(providers.environmentVariable("DIPLAY_OFFICIAL_CERT_SHA256"))
    .getOrElse("bd533a880399f5bf12cd72dcca6714bb634f92ada3dc6ba00492ced71020d7c6")
    .trim()
    .lowercase()
require(Regex("^[a-f0-9]{64}$").matches(officialSigningCertSha256)) {
    "diplayOfficialCertSha256 must be a SHA-256 certificate digest"
}
val updateApiBaseUrl = providers.gradleProperty("diplayUpdateApiBaseUrl")
    .orElse(providers.environmentVariable("DIPLAY_UPDATE_API_BASE_URL"))
    .getOrElse("https://diplay.mgulu.com")
    .trim()
    .trimEnd('/')
run {
    val uri = URI(updateApiBaseUrl)
    require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.query == null && uri.fragment == null) {
        "diplayUpdateApiBaseUrl must be an HTTP(S) base URL without credentials, query or fragment"
    }
}

android {
    namespace = "com.shilapi.xcertplay.host"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 23
        buildConfigField(
            "String",
            "OFFICIAL_SIGNING_CERT_SHA256",
            "\"$officialSigningCertSha256\"",
        )
        buildConfigField("String", "UPDATE_API_BASE_URL", "\"$updateApiBaseUrl\"")
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        // Legacy findings are baselined; only new findings fail the build.
        baseline = file("lint-baseline.xml")
        abortOnError = true
        // The check only fires because an old fragment is a transitive dependency of media3;
        // this app deliberately registers activity results without using fragments.
        disable += "InvalidFragmentVersionForActivityResult"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // The UI suite covers several SDKs and locale-specific resource sandboxes. 1g sat right at the
        // ceiling: adding one more Robolectric class pushed a full run into OutOfMemoryError in
        // unrelated tests, on CI and locally both, which is what BydSettingsDecoyTest measured.
        unitTests.all { it.maxHeapSize = "2g" }
        // The Robolectric suite is the longest CI task. Each fork owns an isolated sandbox, so two
        // forks cut the wall clock without sharing locale or resource state between tests.
        unitTests.all { it.maxParallelForks = 2 }
    }
}

dependencies {
    implementation(project(":pioneer-adapter"))
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    api(project(":shared"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(libs.zxing.core)
    // implementation, never api: only the tracker compiled into this module may touch Umeng, so a
    // consumer cannot call the SDK around the Analytics facade.
    if (umengAnalytics) {
        implementation(libs.umeng.common)
        implementation(libs.umeng.asms)
        implementation(libs.umeng.apm)
    }
    testImplementation(libs.junit)
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("org.mockito:mockito-core:5.20.0")
    testImplementation(libs.jmdns)
}

abstract class BuildCamryFieldTestAssets @Inject constructor(
    private val execOperations: org.gradle.process.ExecOperations,
) : DefaultTask() {
    @get:InputFile abstract val script: RegularFileProperty
    @get:InputFile abstract val nativeSource: RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun build() {
        execOperations.exec {
            commandLine("bash", script.get().asFile.absolutePath, outputDirectory.get().asFile.absolutePath)
        }
    }
}

val buildCamryFieldTestAssets by tasks.registering(BuildCamryFieldTestAssets::class) {
    script.set(rootProject.layout.projectDirectory.file("bluetooth-probe/scripts/build-iap-auth-chip.sh"))
    nativeSource.set(rootProject.layout.projectDirectory.file("bluetooth-probe/src/main/cpp/iap_auth_chip.c"))
    outputDirectory.set(layout.buildDirectory.dir("generated/camry-field-test-assets"))
}
androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(buildCamryFieldTestAssets, BuildCamryFieldTestAssets::outputDirectory)
}
