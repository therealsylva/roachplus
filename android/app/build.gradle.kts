plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val configuredRelay = providers.environmentVariable("ROACH_RELAY_URL").orElse("").get()
val configuredKey = providers.environmentVariable("ROACH_BURNER_KEY").orElse("").get()
require(configuredRelay.isEmpty() || configuredRelay.matches(Regex("https://[a-zA-Z0-9.-]+(:[0-9]+)?"))) {
    "ROACH_RELAY_URL must be an HTTPS origin without a path or trailing slash."
}
require(configuredKey.isEmpty() || configuredKey.matches(Regex("[a-zA-Z0-9_-]{32,}"))) {
    "ROACH_BURNER_KEY must be a URL-safe value of at least 32 characters."
}

android {
    namespace = "org.roachplus"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.roachplus"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "RELAY_URL", "\"$configuredRelay\"")
        buildConfigField("String", "BURNER_KEY", "\"$configuredKey\"")
    }

    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
