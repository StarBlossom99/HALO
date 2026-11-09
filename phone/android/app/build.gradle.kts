import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Team signing key lives next to the repo (Project_3/signing), never inside it. See docs/setup.md.
val signingDir = rootProject.projectDir.resolve("../../../signing").canonicalFile
val keyPropertiesFile = signingDir.resolve("key.properties")
if (!keyPropertiesFile.isFile) {
    throw GradleException(
        "Signing key not found: ${keyPropertiesFile.path}\n" +
            "Put safeshift.jks and key.properties in ${signingDir.path} (see docs/setup.md)."
    )
}
val keyProperties = Properties().apply { keyPropertiesFile.inputStream().use { load(it) } }

android {
    namespace = "com.safeshift.app"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // Must match the watch app's applicationId for the Wear Data Layer to deliver messages.
        applicationId = "com.safeshift.app"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    // The phone and watch apps must be signed with the same key for the Wear Data Layer, and
    // installed builds only update over the same signature -- so every build uses the team key.
    signingConfigs {
        create("team") {
            storeFile = signingDir.resolve(keyProperties.getProperty("storeFile"))
            storePassword = keyProperties.getProperty("storePassword")
            keyAlias = keyProperties.getProperty("keyAlias")
            keyPassword = keyProperties.getProperty("keyPassword")
        }
    }

    // debug, profile (added by the Flutter plugin) and release
    buildTypes.configureEach {
        signingConfig = signingConfigs.getByName("team")
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // Wear OS Data Layer (MessageClient) for talking to the watch app. Used from step 1.
    implementation("com.google.android.gms:play-services-wearable:19.0.0")

    // JVM 단위 테스트(src/test). 로그인 세션의 판정 로직(AuthCore, HttpAuthServer)을 기기 없이 검사한다.
    // org.json은 Android에 들어 있지만 JVM 테스트에서는 빈 껍데기라 실제 구현을 따로 넣는다.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
