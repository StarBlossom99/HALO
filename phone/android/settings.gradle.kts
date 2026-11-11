pluginManagement {
    val flutterSdkPath =
        run {
            val properties = java.util.Properties()
            file("local.properties").inputStream().use { properties.load(it) }
            val flutterSdkPath = properties.getProperty("flutter.sdk")
            require(flutterSdkPath != null) { "flutter.sdk not set in local.properties" }
            flutterSdkPath
        }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.1.0" apply false
    id("org.jetbrains.kotlin.android") version "2.4.0" apply false
    // 8단계 FCM: app/google-services.json을 읽어 Firebase 설정 리소스를 만든다(docs/setup.md 4절 "Firebase").
    id("com.google.gms.google-services") version "4.5.0" apply false
}

// 팀 빌드는 JDK 21로만 한다(docs/setup.md "JDK 21 맞추기"). 다른 JDK로 켜지면 알아보기 어려운 오류 대신 여기서 멈춘다.
if (JavaVersion.current().majorVersion != "21") {
    throw GradleException(
        // 한국어 Windows의 JDK 17은 CP949로 출력해 한글이 깨지므로 영어 줄을 먼저 둔다.
        "JDK 21 required (current: JDK ${JavaVersion.current().majorVersion}, ${System.getProperty("java.home")}).\n" +
        "폰은 JDK 21로 빌드해야 합니다. 지금 Gradle은 JDK ${JavaVersion.current().majorVersion}" +
            "(${System.getProperty("java.home")})로 실행 중입니다. flutter config --jdk-dir <JDK 21 경로>, " +
            "JAVA_HOME, Android Studio의 Gradle JDK를 21로 바꾸세요."
    )
}

include(":app")
