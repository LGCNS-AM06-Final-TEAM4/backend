package com.yorijori.identity.config;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.security.TestJwtProperties;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

class SwaggerTest extends TestJwtProperties {

    private static final String LOGIN = "$.paths['/api/v1/auth/oauth/{provider}/login'].post";
    private static final String REFRESH = "$.paths['/api/v1/auth/token/refresh'].post";
    private static final String LOGOUT = "$.paths['/api/v1/auth/logout'].post";
    private static final String USER_BATCH = "$.paths['/internal/v1/users/batch'].post";

    @Nested
    @SpringBootTest(properties = "SWAGGER_ENABLED=true")
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class Enabled {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void opensDocsWithoutLoginButKeepsOtherPathsProtected() throws Exception {
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/users/me")).andExpect(status().isUnauthorized());
        }

        @Test
        void documentsLogin() throws Exception {
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath(LOGIN + ".summary").value("API-ID-001 소셜 로그인"))
                    .andExpect(jsonPath(LOGIN + ".responses['200'].headers", hasKey("Set-Cookie")))
                    .andExpect(jsonPath(LOGIN + ".responses['400'].description",
                            containsString("UNSUPPORTED_PROVIDER")))
                    .andExpect(jsonPath(LOGIN + ".responses['400'].description",
                            containsString("VALIDATION_ERROR")))
                    .andExpect(jsonPath(LOGIN + ".responses['401'].description", containsString("OAUTH_FAILED")))
                    .andExpect(jsonPath(LOGIN + ".responses['500'].description", containsString("INTERNAL_ERROR")))
                    .andExpect(jsonPath(LOGIN + ".responses['503'].description", containsString("SERVICE_UNAVAILABLE")));
        }

        @Test
        void documentsRefreshTokenAsCookie() throws Exception {
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(jsonPath(REFRESH + ".summary").value("API-ID-002 토큰 재발급"))
                    .andExpect(jsonPath(REFRESH + ".security[0]", hasKey("refreshToken")))
                    .andExpect(jsonPath("$.components.securitySchemes.refreshToken.in").value("cookie"))
                    .andExpect(jsonPath("$.components.securitySchemes.refreshToken.name").value("refresh_token"))
                    .andExpect(jsonPath(REFRESH + ".responses['200'].headers", hasKey("Set-Cookie")))
                    .andExpect(jsonPath(REFRESH + ".responses['401'].description",
                            containsString("INVALID_REFRESH_TOKEN")))
                    .andExpect(jsonPath(REFRESH + ".responses['500'].description", containsString("INTERNAL_ERROR")));
        }

        @Test
        void documentsLogout() throws Exception {
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(jsonPath(LOGOUT + ".summary").value("API-ID-003 로그아웃"))
                    .andExpect(jsonPath(LOGOUT + ".security[0]", hasKey("refreshToken")))
                    // 쿠키는 브라우저가 보내므로 문서에 입력 칸을 만들지 않는다
                    .andExpect(jsonPath(LOGOUT + ".parameters").doesNotExist())
                    .andExpect(jsonPath(LOGOUT + ".responses['200'].headers", hasKey("Set-Cookie")))
                    .andExpect(jsonPath(LOGOUT + ".responses['401'].description", containsString("UNAUTHORIZED")))
                    .andExpect(jsonPath(LOGOUT + ".responses['500'].description", containsString("INTERNAL_ERROR")));
        }

        @Test
        void documentsUserBatchWithInternalKey() throws Exception {
            mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(jsonPath(USER_BATCH + ".summary").value("API-ID-I01 사용자 프로필 일괄 조회"))
                    .andExpect(jsonPath(USER_BATCH + ".security[0]", hasKey("internalKey")))
                    .andExpect(jsonPath("$.components.securitySchemes.internalKey.in").value("header"))
                    .andExpect(jsonPath("$.components.securitySchemes.internalKey.name").value("X-Internal-Key"))
                    .andExpect(jsonPath(USER_BATCH + ".responses['400'].description", containsString("TOO_MANY_IDS")))
                    .andExpect(jsonPath(USER_BATCH + ".responses['400'].description",
                            containsString("VALIDATION_ERROR")))
                    .andExpect(jsonPath(USER_BATCH + ".responses['401'].description", containsString("UNAUTHORIZED")))
                    .andExpect(jsonPath(USER_BATCH + ".responses['500'].description",
                            containsString("INTERNAL_ERROR")));
        }
    }

    @Nested
    @SpringBootTest
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class DisabledByDefault {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void servesNoDocs() throws Exception {
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        }
    }
}
