package com.safeshift.server.health;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.safeshift.server.auth.ApiSecurityErrorHandler;
import com.safeshift.server.auth.SecurityConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

// 토큰 없이 호출할 수 있는지도 함께 확인하도록 실제 보안 설정을 켠다.
@WebMvcTest(value = HealthController.class, properties = "safeshift.jwt.secret=test-secret-key-0123456789-0123456789")
@Import({SecurityConfig.class, ApiSecurityErrorHandler.class})
class HealthControllerTest {

    @Autowired
    MockMvc mockMvc;

    @MockitoBean
    JdbcTemplate jdbcTemplate;

    @Test
    void returnsOkWhenDbResponds() throws Exception {
        given(jdbcTemplate.queryForObject(anyString(), eq(Integer.class))).willReturn(1);

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.db").value("UP"));
    }

    @Test
    void returns503WhenDbIsDown() throws Exception {
        given(jdbcTemplate.queryForObject(anyString(), eq(Integer.class)))
                .willThrow(new DataAccessResourceFailureException("down"));

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data.db").value("DOWN"));
    }
}
