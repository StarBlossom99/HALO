pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// 팀 빌드는 JDK 21로만 한다(docs/setup.md "JDK 21 맞추기"). 다른 JDK로 켜지면 알아보기 어려운 오류 대신 여기서 멈춘다.
// JDK 25에서는 Gradle 8.12가 이 파일을 컴파일하다 먼저 실패할 수 있다(`Unsupported class file major version 69`).
if (JavaVersion.current().majorVersion != "21") {
    throw GradleException(
        // 한국어 Windows의 JDK 17은 CP949로 출력해 한글이 깨지므로 영어 줄을 먼저 둔다.
        "JDK 21 required (current: JDK ${JavaVersion.current().majorVersion}, ${System.getProperty("java.home")}).\n" +
        "워치는 JDK 21로 빌드해야 합니다. 지금 Gradle은 JDK ${JavaVersion.current().majorVersion}" +
            "(${System.getProperty("java.home")})로 실행 중입니다. JAVA_HOME과 Android Studio의 Gradle JDK를 21로 바꾸세요."
    )
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "safe_shift_watch"
include(":app")
