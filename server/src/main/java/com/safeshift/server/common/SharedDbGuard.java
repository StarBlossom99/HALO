package com.safeshift.server.common;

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
 * prod는 local·shared와 함께 켜지 못한다. local은 저장소에 공개된 개발용 JWT 키를 쓰고, shared는 팀원 PC용 설정이다.
 */
public class SharedDbGuard implements EnvironmentPostProcessor, Ordered {

    /** bootRunShared가 검사를 통과했다는 표시. 환경 변수로는 켤 수 없도록 시스템 속성만 본다. */
    static final String APPROVED_PROPERTY = "safeshift.shared-db-approved";

    /** 로컬로 보는 호스트. 이 밖의 주소는 공용 DB로 본다. */
    /** 클라우드 VM에서 켜는 운영 프로필. 이 프로필이면 공용 DB에 붙어도 된다. */
    static final String PROD_PROFILE = "prod";

    /** prod와 함께 켜면 안 되는 개발용 프로필. */
    private static final Set<String> DEV_PROFILES = Set.of("local", "shared");

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    /** jdbc:mysql://호스트:포트/... 에서 호스트를 꺼낸다. IPv6는 대괄호째 꺼낸다. */
    private static final Pattern JDBC_HOST = Pattern.compile("^jdbc:[a-z]+://(\\[[^\\]]+\\]|[^:/?,]+)");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String reason = violation(environment.getProperty("spring.datasource.url"),
                Boolean.getBoolean(APPROVED_PROPERTY), Set.copyOf(Arrays.asList(environment.getActiveProfiles())));
        if (reason != null) {
            throw new IllegalStateException(reason);
        }
    }

    /**
     * [url]이 공용 DB인데 [approved]도 prod 프로필도 아니면 거절 이유를, 괜찮으면 null을 돌려준다.
     * prod가 local·shared와 함께 켜져 있으면 주소와 상관없이 거절한다.
     */
    static String violation(String url, boolean approved, Set<String> activeProfiles) {
        boolean prod = activeProfiles.contains(PROD_PROFILE);
        if (prod && activeProfiles.stream().anyMatch(DEV_PROFILES::contains)) {
            return "prod 프로필은 local·shared 프로필과 함께 켜지 않습니다(local은 저장소에 공개된 개발용 JWT 키를 씁니다). "
                    + "SPRING_PROFILES_ACTIVE=prod 하나만 두세요(docs/deploy.md).";
        }
        if (url == null || approved || prod) {
            return null;
        }
        Matcher matcher = JDBC_HOST.matcher(url);
        if (!matcher.find() || LOCAL_HOSTS.contains(matcher.group(1).toLowerCase(Locale.ROOT))) {
            return null;
        }
        return "공용 DB(로컬이 아닌 주소)는 gradlew bootRunShared나 클라우드 VM의 prod 프로필로만 켭니다. "
                + "평소 개발은 server/.env의 로컬 DB를 쓰고, DB_* 나 SPRING_DATASOURCE_* 환경 변수가 있으면 지우세요.";
    }

    // .env와 .env.shared를 읽는 설정 처리(ConfigDataEnvironmentPostProcessor)가 끝난 뒤의 최종 값을 봐야 한다.
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
