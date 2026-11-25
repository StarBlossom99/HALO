plugins {
	java
	id("org.springframework.boot") version "4.1.2"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.safeshift"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	// 8단계 관리자 푸시(FCM) 발송. 서비스 계정 키가 없으면 푸시만 꺼진다(push/PushConfig.java).
	implementation("com.google.firebase:firebase-admin:9.11.0")
	runtimeOnly("com.mysql:mysql-connector-j")
	runtimeOnly("org.flywaydb:flyway-mysql")
	testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
	useJUnitPlatform()
}

/**
 * bootRun에 넘긴 --spring.profiles.active·include 값과 SPRING_PROFILES_ACTIVE·INCLUDE 환경 변수에서 프로필 이름을 모은다.
 * 글자 일부가 아니라 쉼표로 나눈 이름 전체로 비교해, production_copy 같은 다른 값에 걸리지 않게 한다(PR #169 리뷰).
 */
fun requestedProfiles(args: List<String>): Set<String> {
	val option = Regex("^--spring\\.profiles\\.(active|include)=(.*)$")
	val values = args.mapNotNull { option.find(it)?.groupValues?.get(2) } +
		listOfNotNull(System.getenv("SPRING_PROFILES_ACTIVE"), System.getenv("SPRING_PROFILES_INCLUDE"))
	return values.flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

// gradlew bootRun은 개발 전용이므로 local 프로필(시험 계정, 개발용 JWT 키)을 켠다. 빌드한 jar에는 적용되지 않는다.
// 로컬 DB(.env)만 쓴다. 공용 DB는 아래 bootRunShared로만 켠다.
tasks.bootRun {
	systemProperty("spring.profiles.active", "local")
	doFirst {
		// --args나 환경 변수로 shared·prod 프로필을 켜서 안전장치를 건너뛰지 못하게 막는다.
		// prod는 클라우드 VM에서 jar로만 켠다(docs/deploy.md). 서버의 SharedDbGuard도 따로 막는다.
		val requested = requestedProfiles(args.orEmpty())
		if ("shared" in requested) {
			throw GradleException("공용 DB는 gradlew bootRunShared로만 켭니다.")
		}
		if ("prod" in requested) {
			throw GradleException("prod 프로필은 클라우드 VM에서 jar로만 켭니다(docs/deploy.md).")
		}
	}
}

// 저장소 폴더. 안전장치의 git 명령을 여기서 실행한다.
val repoDir: File = rootDir.parentFile

/** [repoDir]에서 git 명령을 실행해 출력(앞뒤 공백 제거)을 돌려준다. 실패하면 null이다. */
fun git(repoDir: File, vararg command: String): String? {
	val process = ProcessBuilder(listOf("git") + command).directory(repoDir).redirectErrorStream(true).start()
	val output = process.inputStream.bufferedReader().readText().trim()
	return if (process.waitFor() == 0) output else null
}

// 공용 DB로 서버를 켠다(local + shared 프로필, server/.env.shared). 다른 브랜치의 Flyway 파일과 시드가
// 공용 DB에 실행되는 사고를 막으려고, 최신 main이고 커밋하지 않은 변경이 없을 때만 실행한다.
tasks.register<org.springframework.boot.gradle.tasks.run.BootRun>("bootRunShared") {
	group = "application"
	description = "최신 main으로 공용 DB(server/.env.shared)에 서버를 켭니다."
	// bootRun에서 값을 빌려 오면 bootRun이 먼저 실행되므로(로컬 DB로 서버가 켜짐) 직접 지정한다.
	mainClass.set("com.safeshift.server.ServerApplication")
	classpath = sourceSets["main"].runtimeClasspath
	systemProperty("spring.profiles.active", "local,shared")
	// 서버 쪽 SharedDbGuard가 보는 승인 표시. doFirst 검사가 실패하면 서버가 실행되지 않으므로 함께 넘어가지 않는다.
	systemProperty("safeshift.shared-db-approved", "true")
	doFirst {
		val envShared = File(repoDir, "server/.env.shared")
		if (!envShared.isFile) {
			throw GradleException("server/.env.shared가 없습니다. 팀 채널의 공용 DB 값으로 만든 뒤 다시 실행하세요.")
		}
		// 공용 서버는 같은 Wi-Fi의 다른 기기도 접속하므로(2026-11-09 통합 시험 방식), 저장소에 공개된 개발용 키로
		// 켜지 않는다. 서버도 shared 프로필에서 JWT_SECRET이 없으면 시작하지 않지만, 여기서 먼저 알기 쉽게 알린다.
		val jwtSecret = envShared.readLines()
			.map { it.trim() }
			.firstOrNull { it.startsWith("JWT_SECRET=") }
			?.removePrefix("JWT_SECRET=")
			?.trim()
		if (jwtSecret == null || jwtSecret.toByteArray(Charsets.UTF_8).size < 32 || jwtSecret.startsWith("local-development-only")) {
			throw GradleException(
				"server/.env.shared에 JWT_SECRET(32바이트 이상, 개발용 키가 아닌 값)이 없습니다. " +
					"팀 채널의 값을 한 줄로 넣거나 openssl rand -base64 48로 만든 뒤 다시 실행하세요(server/README.md)."
			)
		}
		val branch = git(repoDir, "rev-parse", "--abbrev-ref", "HEAD")
		if (branch != "main") {
			throw GradleException("공용 DB는 main에서만 켭니다. 지금 브랜치: $branch")
		}
		if (git(repoDir, "fetch", "-q", "origin", "main") == null) {
			throw GradleException("origin/main을 받지 못했습니다. 네트워크를 확인한 뒤 다시 실행하세요.")
		}
		if (git(repoDir, "rev-parse", "HEAD") != git(repoDir, "rev-parse", "origin/main")) {
			throw GradleException("로컬 main이 origin/main과 다릅니다. git pull 후 다시 실행하세요.")
		}
		// 새로 만들고 git에 추가하지 않은 파일(예: V3__test.sql)도 classpath에 들어가 공용 DB에 적용되므로 함께 본다.
		val changes = git(repoDir, "status", "--porcelain", "--untracked-files=all")
		if (changes == null || changes.isNotEmpty()) {
			throw GradleException("커밋하지 않은 변경이나 새 파일이 있습니다. 공용 DB는 깨끗한 main으로만 켭니다.\n$changes")
		}
		// .gitignore에 걸려 status에 안 보이는 파일도 server/src 안에 있으면 서버에 실려 가므로 막는다.
		val ignoredInSrc = git(repoDir, "status", "--porcelain", "--ignored", "--untracked-files=all", "--", "server/src")
		if (ignoredInSrc == null || ignoredInSrc.isNotEmpty()) {
			throw GradleException("server/src 안에 git이 관리하지 않는 파일이 있습니다.\n$ignoredInSrc")
		}
	}
}
