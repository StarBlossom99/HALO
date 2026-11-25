package com.safeshift.server.common;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 서버가 DB에 붙기 전에 최종 접속 주소를 검사해, 로컬이 아닌 DB(공용 DB)는 gradlew bootRunShared로 켰거나
 * 클라우드 VM의 prod 프로필(docs/deploy.md)일 때만 허용한다.
 * 환경 변수(DB_HOST, SPRING_DATASOURCE_URL), IDE 직접 실행, --args 어느 경로로 주소가 바뀌어도 여기서 막는다.
 * bootRunShared는 최신 main 검사를 통과한 뒤 시스템 속성 [APPROVED_PROPERTY]를 넘긴다.
 * prod는 VM의 systemd가 넘기는 시스템 속성 [CLOUD_VM_PROPERTY]가 있어야 하고, local·shared와 함께 켜지 못하며,
 * 작업 폴더에 .env가 없어야 하고, DB 연결에 TLS를 강제해야 한다(PR #169 리뷰).
 */
public class SharedDbGuard implements EnvironmentPostProcessor, Ordered {

    /** bootRunShared가 검사를 통과했다는 표시. 환경 변수로는 켤 수 없도록 시스템 속성만 본다. */
    static final String APPROVED_PROPERTY = "safeshift.shared-db-approved";

    /**
     * 클라우드 VM의 systemd 실행 명령(deploy.md safeshift.service)에만 넣는 표시. 팀원 PC에서 IDE나 java -jar로
     * prod를 켜 최신 main 검사 없이 공용 DB에 붙는 것을 막는다. 환경 변수로는 켤 수 없도록 시스템 속성만 본다.
     */
    static final String CLOUD_VM_PROPERTY = "safeshift.cloud-vm";

    /** 클라우드 VM에서 켜는 운영 프로필. */
    static final String PROD_PROFILE = "prod";

    /** prod와 함께 켜면 안 되는 개발용 프로필. local은 저장소에 공개된 개발용 JWT 키를 쓰고, shared는 팀원 PC용 설정이다. */
    private static final Set<String> DEV_PROFILES = Set.of("local", "shared");

    /** 로컬로 보는 호스트. 이 밖의 주소는 공용 DB로 본다. */
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    /** jdbc:mysql://호스트:포트/... 에서 호스트를 꺼낸다. IPv6는 대괄호째 꺼낸다. */
    private static final Pattern JDBC_HOST = Pattern.compile("^jdbc:[a-z]+://(\\[[^\\]]+\\]|[^:/?,]+)");

    /** 접속 주소의 sslMode 값. 같은 이름이 여러 번 나올 수 있어 모두 본다. */
    private static final Pattern SSL_MODE = Pattern.compile("[?&]sslMode=([^&]*)", Pattern.CASE_INSENSITIVE);

    /** 암호화를 강제하는 sslMode 값. PREFERRED는 DB가 지원하지 않으면 평문으로 넘어가므로 넣지 않는다. */
    private static final Set<String> TLS_MODES = Set.of("REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String reason = violation(environment.getProperty("spring.datasource.url"),
                Boolean.getBoolean(APPROVED_PROPERTY), Set.copyOf(Arrays.asList(environment.getActiveProfiles())),
                Boolean.getBoolean(CLOUD_VM_PROPERTY), Files.exists(Path.of(".env")));
        if (reason != null) {
            throw new IllegalStateException(reason);
        }
    }

    /**
     * 켜도 되면 null을, 아니면 거절 이유를 돌려준다.
     *
     * @param url 최종 DB 접속 주소
     * @param approved bootRunShared가 넘긴 승인 표시
     * @param activeProfiles 켜진 프로필
     * @param cloudVm VM systemd가 넘긴 표시
     * @param envFilePresent 작업 폴더에 .env가 있는지(application.properties가 읽는 파일)
     */
    static String violation(String url, boolean approved, Set<String> activeProfiles, boolean cloudVm,
            boolean envFilePresent) {
        if (activeProfiles.contains(PROD_PROFILE)) {
            return prodViolation(url, activeProfiles, cloudVm, envFilePresent);
        }
        if (url == null || approved) {
            return null;
        }
        Matcher matcher = JDBC_HOST.matcher(url);
        if (!matcher.find() || LOCAL_HOSTS.contains(matcher.group(1).toLowerCase(Locale.ROOT))) {
            return null;
        }
        return "공용 DB(로컬이 아닌 주소)는 gradlew bootRunShared나 클라우드 VM의 prod 프로필로만 켭니다. "
                + "평소 개발은 server/.env의 로컬 DB를 쓰고, DB_* 나 SPRING_DATASOURCE_* 환경 변수가 있으면 지우세요.";
    }

    private static String prodViolation(String url, Set<String> activeProfiles, boolean cloudVm,
            boolean envFilePresent) {
        if (activeProfiles.stream().anyMatch(DEV_PROFILES::contains)) {
            return "prod 프로필은 local·shared 프로필과 함께 켜지 않습니다(local은 저장소에 공개된 개발용 JWT 키를 씁니다). "
                    + "SPRING_PROFILES_ACTIVE=prod 하나만 두세요(docs/deploy.md).";
        }
        if (!cloudVm) {
            return "prod 프로필은 클라우드 VM에서 systemd(safeshift.service)로만 켭니다. "
                    + "팀원 PC에서는 로컬 DB(gradlew bootRun)나 gradlew bootRunShared를 쓰세요(docs/deploy.md).";
        }
        if (envFilePresent) {
            return "prod 프로필은 .env 파일이 있는 폴더에서 켜지 않습니다. 값은 /etc/safeshift/env의 환경 변수로만 받습니다. "
                    + "빠진 값이 .env로 조용히 채워지지 않게 하기 위해서입니다(docs/deploy.md).";
        }
        if (url != null && !tlsEnforced(url)) {
            return "prod 프로필의 DB 접속 주소는 TLS를 강제해야 합니다(sslMode=REQUIRED 이상). "
                    + "SPRING_DATASOURCE_URL 환경 변수가 application-prod.properties의 주소를 덮어쓰지 않았는지 보세요.";
        }
        return null;
    }

    /** [url]에 sslMode가 하나 이상 있고 모두 암호화를 강제하는 값이면 참이다. */
    static boolean tlsEnforced(String url) {
        Matcher matcher = SSL_MODE.matcher(url);
        boolean found = false;
        while (matcher.find()) {
            if (!TLS_MODES.contains(matcher.group(1).toUpperCase(Locale.ROOT))) {
                return false;
            }
            found = true;
        }
        return found;
    }

    // .env와 .env.shared를 읽는 설정 처리(ConfigDataEnvironmentPostProcessor)가 끝난 뒤의 최종 값을 봐야 한다.
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
