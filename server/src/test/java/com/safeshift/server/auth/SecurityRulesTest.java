package com.safeshift.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.safeshift.server.auth.AuthDtos.TokenResponse;
import com.safeshift.server.user.MeController;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.WorkerAccountController;
import com.safeshift.server.user.WorkerAccountService;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** 실제 서명한 토큰으로 경로별 권한 규칙과 오류 응답 형식을 확인한다. */
@WebMvcTest(value = {AuthController.class, MeController.class, WorkerAccountController.class},
        properties = "safeshift.jwt.secret=test-secret-key-0123456789-0123456789")
@Import({SecurityConfig.class, ApiSecurityErrorHandler.class, AccessTokenService.class})
class SecurityRulesTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    AccessTokenService accessTokenService;

    @Autowired
    JwtEncoder jwtEncoder;

    @MockitoBean
    AuthService authService;

    @MockitoBean
    MeService meService;

    @MockitoBean
    WorkerAccountService workerAccountService;

    /** [role] 역할의 유효한 Authorization 헤더 값. */
    private String bearer(Role role) {
        User user = new User(1L, "E1", "시험", "tester", "hash", role);
        return "Bearer " + accessTokenService.issue(user);
    }

    @Test
    void tokenIsRequiredOutsidePublicPaths() throws Exception {
        mockMvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false));
        mockMvc.perform(post("/api/auth/logout")).andExpect(status().isUnauthorized());
    }

    @Test
    void workerTokenIsForbiddenOnManagerApi() throws Exception {
        mockMvc.perform(get("/api/manager/anything").header("Authorization", bearer(Role.WORKER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    void managerTokenIsForbiddenOnWorkerApi() throws Exception {
        mockMvc.perform(get("/api/worker/anything").header("Authorization", bearer(Role.MANAGER)))
                .andExpect(status().isForbidden());
    }

    // 아직 API가 없어 404가 정상이다. 403이 아니라는 것은 권한 검사를 통과했다는 뜻이다.
    @Test
    void matchingRolePassesTheRoleCheck() throws Exception {
        mockMvc.perform(get("/api/worker/anything").header("Authorization", bearer(Role.WORKER)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/manager/anything").header("Authorization", bearer(Role.MANAGER)))
                .andExpect(status().isNotFound());
    }

    @Test
    void passwordChangeNeedsLoginButAnyRole() throws Exception {
        String body = "{\"currentPassword\":\"old\",\"newPassword\":\"newpass12\"}";
        mockMvc.perform(post("/api/auth/password").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/password").header("Authorization", bearer(Role.MANAGER))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    void consentAndWatchRegistrationAreWorkerOnly() throws Exception {
        mockMvc.perform(post("/api/worker/consent").header("Authorization", bearer(Role.MANAGER)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/worker/consent").header("Authorization", bearer(Role.WORKER)))
                .andExpect(status().isOk());
        // 14단계 동의 철회도 작업자만 부른다.
        mockMvc.perform(post("/api/worker/consent/withdraw").header("Authorization", bearer(Role.MANAGER)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/worker/consent/withdraw").header("Authorization", bearer(Role.WORKER)))
                .andExpect(status().isOk());
        given(workerAccountService.registerWatch(1L, "node-1")).willReturn("node-1");
        mockMvc.perform(post("/api/worker/devices").header("Authorization", bearer(Role.WORKER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":\"node-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nodeId").value("node-1"));
        mockMvc.perform(post("/api/worker/devices").header("Authorization", bearer(Role.WORKER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nodeId\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        Instant past = Instant.now().minusSeconds(60);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject("1")
                .issuedAt(past.minusSeconds(60))
                .expiresAt(past)
                .claim(AccessTokenService.ROLE_CLAIM, "WORKER")
                .build();
        String token = jwtEncoder
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();

        mockMvc.perform(get("/api/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tamperedTokenIsRejected() throws Exception {
        mockMvc.perform(get("/api/me").header("Authorization", bearer(Role.WORKER) + "x"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginIsPublicAndReturnsTokenFields() throws Exception {
        given(authService.login("tester", "pw"))
                .willReturn(new TokenResponse("access", "refresh", 1L, "tester", "시험", Role.MANAGER));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"tester\",\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.accessToken").value("access"))
                .andExpect(jsonPath("$.data.refreshToken").value("refresh"))
                .andExpect(jsonPath("$.data.userId").value(1))
                .andExpect(jsonPath("$.data.loginId").value("tester"))
                .andExpect(jsonPath("$.data.name").value("시험"))
                .andExpect(jsonPath("$.data.role").value("MANAGER"));
    }

    // 웹 대시보드 화면 파일은 토큰 없이 열린다. 웹을 빌드했으면(static/에 파일이 있으면) 200, 아니면 404이므로
    // 상태 코드를 정하지 않고 401이 아닌지만 본다(PR #142 리뷰: 빌드한 PC에서 isNotFound가 깨졌음).
    @Test
    void webDashboardFilesArePublic() throws Exception {
        for (String path : new String[] {"/", "/index.html", "/assets/index.js", "/favicon.svg"}) {
            mockMvc.perform(get(path))
                    .andExpect(result -> assertThat(result.getResponse().getStatus()).as(path).isNotEqualTo(401));
        }
    }

    // 화면 파일 말고 다른 경로는 여전히 토큰이 필요하다.
    @Test
    void otherNonApiPathsStillNeedLogin() throws Exception {
        mockMvc.perform(get("/secret.html")).andExpect(status().isUnauthorized());
    }

    // 세션 로그아웃은 로그인이 필요하고 refresh 토큰을 body로 받는다.
    @Test
    void sessionLogoutNeedsLoginAndToken() throws Exception {
        String body = "{\"refreshToken\":\"r\"}";
        mockMvc.perform(post("/api/auth/logout/session").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/logout/session").header("Authorization", bearer(Role.MANAGER))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/auth/logout/session").header("Authorization", bearer(Role.MANAGER))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    void missingLoginFieldIsBadRequest() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"tester\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }
}
