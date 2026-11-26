import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Team signing key and Samsung SDK live next to the repo (Project_3/signing, Project_3/1.4.1),
// never inside it. See docs/setup.md.
val workspaceDir = rootProject.projectDir.resolve("../..").canonicalFile
val signingDir = workspaceDir.resolve("signing")
val keyPropertiesFile = signingDir.resolve("key.properties")
if (!keyPropertiesFile.isFile) {
    throw GradleException(
        "Signing key not found: ${keyPropertiesFile.path}\n" +
            "Put safeshift.jks and key.properties in ${signingDir.path} (see docs/setup.md)."
    )
}
val keyProperties = Properties().apply { keyPropertiesFile.inputStream().use { load(it) } }
val samsungSdkAar = workspaceDir.resolve("1.4.1/libs/samsung-health-sensor-api-1.4.1.aar")
if (!samsungSdkAar.isFile) {
    throw GradleException(
        "Samsung Health Sensor SDK not found: ${samsungSdkAar.path}\n" +
            "Put the SDK folder 1.4.1/ next to the repo (see docs/setup.md)."
    )
}

android {
    // Same applicationId as the phone app (com.safeshift.app) -- required for the Wear Data
    // Layer API to reliably route messages on Wear OS Powered by Samsung: confirmed on real hardware that a different watch-app package name
    // (previously .wear) left CapabilityClient.getCapability() always returning 0 nodes and
    // Play Services logging "Failed to deliver message to AppKey[<hidden>...]" on the phone,
    // across two different Samsung phones, surviving reboots/cache-clears/re-pairing -- and
    // Samsung's own official companion-app guide (developer.samsung.com/sdp/blog, "From Wrist
    // to Hand") explicitly assumes the watch module's applicationId matches the phone app's.
    // Kotlin sources keep the original package; only applicationId changed in the new repo.
    namespace = "com.lifecare.p_safety_solution"
    compileSdk = 35

    // The phone and watch apps share an applicationId and must be signed with the same key for
    // the Wear Data Layer, and installed builds only update over the same signature -- so debug
    // and release builds on every PC use the team key.
    signingConfigs {
        create("team") {
            storeFile = signingDir.resolve(keyProperties.getProperty("storeFile"))
            storePassword = keyProperties.getProperty("storePassword")
            keyAlias = keyProperties.getProperty("keyAlias")
            keyPassword = keyProperties.getProperty("keyPassword")
        }
    }

    defaultConfig {
        applicationId = "com.safeshift.app"
        // Galaxy Watch4 (Wear OS 3 / API 30) is the SDK's minimum supported device --
        // see Samsung Health Sensor SDK docs ("Galaxy Watch4 series and later").
        minSdk = 30
        targetSdk = 35
        versionCode = 24
        versionName = "0.1.23"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("team")
        }
        release {
            signingConfig = signingConfigs.getByName("team")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    // Samsung Health Sensor SDK -- NOT on Maven, downloaded manually from
    // https://developer.samsung.com/health/sensor. Referenced in place, not copied into the repo.
    implementation(files(samsungSdkAar))

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")

    // Wear OS Data Layer API -- for relaying tracker data from this watch app to the phone
    // app (MessageClient/DataClient), once the Sensor SDK wiring itself is in and verified.
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
}
