plugins { alias(libs.plugins.android.application) }

android {
    namespace = "com.shilapi.xcertplay.n5relay"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "com.shilapi.xcertplay.n5relay"
        minSdk = 21
        targetSdk = 23
        versionCode = 4
        versionName = "1.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation("androidx.core:core:1.13.1")
    testImplementation("junit:junit:4.13.2")
}
