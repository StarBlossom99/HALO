import java.util.Properties

plugins {
    id("com.android.application")
    // 8단계 FCM. google-services.json(패키지 com.safeshift.app)으로 Firebase를 초기화한다.
    id("com.google.gms.google-services")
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
        // 기기 계측 테스트(src/androidTest). 14단계 폰 DB 암호화를 에뮬레이터·실기기에서 확인한다(PhoneDbInstrumentedTest).
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    // AGP는 서명 블록에 Play 스토어용 의존성 정보를 매번 새로 암호화해 넣어, 같은 커밋도 빌드마다 SHA-256이 달라진다.
    // Play 스토어로 배포하지 않으므로 넣지 않는다(2026-12-02, scripts/build-release-apk.sh).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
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

    // 8단계 관리자 푸시. firebase_messaging(Flutter 플러그인) 없이 네이티브 FirebaseMessagingService로 받는다(2026-11-11 결정).
    // BoM으로 Firebase 라이브러리 버전을 맞춘다(35.1.0 = firebase-messaging 26.0.1).
    implementation(platform("com.google.firebase:firebase-bom:35.1.0"))
    implementation("com.google.firebase:firebase-messaging")

    // 14단계 폰 DB 보호: 폰 내부 DB를 SQLCipher로 암호화한다(2026-11-10 팀 확정, PhoneDb.kt). 4.20.0은 androidx.sqlite 2.7.0을 함께 가져온다.
    implementation("net.zetetic:sqlcipher-android:4.20.0@aar")
    implementation("androidx.sqlite:sqlite:2.7.0")

    // JVM 단위 테스트(src/test). 로그인 세션의 판정 로직(AuthCore, HttpAuthServer)을 기기 없이 검사한다.
    // org.json은 Android에 들어 있지만 JVM 테스트에서는 빈 껍데기라 실제 구현을 따로 넣는다.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // 기기 계측 테스트(src/androidTest). connectedDebugAndroidTest로 돌린다.
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
