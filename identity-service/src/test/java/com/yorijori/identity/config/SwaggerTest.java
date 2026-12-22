package com.yorijori.identity.config;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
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
    private static final String USER_BATCH = "$.paths['/internal/v1/users/batch'].post";

    @Nested
    @SpringBootTest(properties = "SWAGGER_ENABLED=true")
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class Enabled {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void opensUiWithoutLoginButKeepsOtherPathsProtected() throws Exception {
            mockMvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
            mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
            mockMvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk());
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
                    // 온보딩 조회 실패 응답은 아직 구현하지 않았으므로 문서에도 없어야 한다
                    .andExpect(jsonPath(LOGIN + ".responses", not(hasKey("503"))));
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
            for (String path : new String[] {"/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config",
                    "/swagger-ui.html", "/swagger-ui/index.html"}) {
                mockMvc.perform(get(path)).andExpect(status().isNotFound());
            }
        }
    }
}
