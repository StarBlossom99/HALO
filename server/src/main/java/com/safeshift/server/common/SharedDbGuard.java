package com.safeshift.server.common;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 서버가 DB에 붙기 전에 최종 접속 주소를 검사해, 로컬이 아닌 DB(공용 DB)는 gradlew bootRunShared로 켰을 때만 허용한다.
 * 환경 변수(DB_HOST, SPRING_DATASOURCE_URL), IDE 직접 실행, --args 어느 경로로 주소가 바뀌어도 여기서 막는다.
 * bootRunShared는 최신 main 검사를 통과한 뒤 시스템 속성 [APPROVED_PROPERTY]를 넘긴다.
 * 운영 배포 때는 운영 프로필에서 이 검사를 끄는 예외가 필요하다(배포 단계에서 정한다).
 */
public class SharedDbGuard implements EnvironmentPostProcessor, Ordered {

    /** bootRunShared가 검사를 통과했다는 표시. 환경 변수로는 켤 수 없도록 시스템 속성만 본다. */
    static final String APPROVED_PROPERTY = "safeshift.shared-db-approved";

    /** 로컬로 보는 호스트. 이 밖의 주소는 공용 DB로 본다. */
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    /** jdbc:mysql://호스트:포트/... 에서 호스트를 꺼낸다. IPv6는 대괄호째 꺼낸다. */
    private static final Pattern JDBC_HOST = Pattern.compile("^jdbc:[a-z]+://(\\[[^\\]]+\\]|[^:/?,]+)");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String reason = violation(environment.getProperty("spring.datasource.url"),
                Boolean.getBoolean(APPROVED_PROPERTY));
        if (reason != null) {
            throw new IllegalStateException(reason);
        }
    }

    /** [url]이 공용 DB인데 [approved]가 아니면 거절 이유를, 괜찮으면 null을 돌려준다. */
    static String violation(String url, boolean approved) {
        if (url == null || approved) {
            return null;
        }
        Matcher matcher = JDBC_HOST.matcher(url);
        if (!matcher.find() || LOCAL_HOSTS.contains(matcher.group(1).toLowerCase(Locale.ROOT))) {
            return null;
        }
        return "공용 DB(로컬이 아닌 주소)는 gradlew bootRunShared로만 켭니다. "
                + "평소 개발은 server/.env의 로컬 DB를 쓰고, DB_* 나 SPRING_DATASOURCE_* 환경 변수가 있으면 지우세요.";
    }

    // .env와 .env.shared를 읽는 설정 처리(ConfigDataEnvironmentPostProcessor)가 끝난 뒤의 최종 값을 봐야 한다.
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
