package com.yorijori.identity.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class InternalUserControllerTest extends TestJwtProperties {

    private static final String PATH = "/internal/v1/users/batch";
    private static final String KEY_HEADER = "X-Internal-Key";
    private static final String KEY = "test-only-internal-key";

    private static MockHttpServletRequestBuilder batch(String body) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String body(List<String> userIds) {
        return "{\"userIds\":[" + String.join(",", userIds.stream().map(id -> "\"" + id + "\"").toList()) + "]}";
    }

    @Nested
    @SpringBootTest(properties = "INTERNAL_API_KEY=" + KEY)
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class WithKeyConfigured {

        @Autowired
        private MockMvc mockMvc;
        @Autowired
        private UserAccountRepository users;
        @Autowired
        private SocialAccountRepository socialAccounts;
        @Autowired
        private AuthSessionRepository sessions;

        @BeforeEach
        void setUp() {
            sessions.deleteAll();
            socialAccounts.deleteAll();
            users.deleteAll();
        }

        @Test
        void returnsFoundUsersInRequestOrderAndMissingIdsSeparately() throws Exception {
            String first = save("요리왕", "https://img.example/1.png", UserStatus.ACTIVE);
            String second = save("장보기왕", null, UserStatus.ACTIVE);
            String missing = UUID.randomUUID().toString();

            call(List.of(second, missing, first))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.error").value(nullValue()))
                    .andExpect(jsonPath("$.data.items", hasSize(2)))
                    .andExpect(jsonPath("$.data.items[0].userId").value(second))
                    .andExpect(jsonPath("$.data.items[0].nickname").value("장보기왕"))
                    .andExpect(jsonPath("$.data.items[0].profileImageUrl").value(nullValue()))
                    .andExpect(jsonPath("$.data.items[1].userId").value(first))
                    .andExpect(jsonPath("$.data.items[1].nickname").value("요리왕"))
                    .andExpect(jsonPath("$.data.items[1].profileImageUrl").value("https://img.example/1.png"))
                    .andExpect(jsonPath("$.data.items[1].length()").value(3))
                    .andExpect(jsonPath("$.data.notFoundIds", hasSize(1)))
                    .andExpect(jsonPath("$.data.notFoundIds[0]").value(missing));
        }

        @Test
        void hidesNicknameAndImageOfWithdrawnUser() throws Exception {
            String withdrawn = save("원래이름", "https://img.example/old.png", UserStatus.WITHDRAWN);

            call(List.of(withdrawn))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items[0].userId").value(withdrawn))
                    .andExpect(jsonPath("$.data.items[0].nickname").value("탈퇴한 사용자"))
                    .andExpect(jsonPath("$.data.items[0].profileImageUrl").value(nullValue()))
                    .andExpect(jsonPath("$.data.notFoundIds", hasSize(0)))
                    .andExpect(content().string(not(containsString("원래이름"))))
                    .andExpect(content().string(not(containsString("old.png"))));
        }

        @Test
        void returnsDuplicatedIdsOnce() throws Exception {
            String user = save("요리왕", null, UserStatus.ACTIVE);
            String missing = UUID.randomUUID().toString();

            call(List.of(user, user, missing, missing))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items", hasSize(1)))
                    .andExpect(jsonPath("$.data.notFoundIds", hasSize(1)));
        }

        @Test
        void returnsEmptyListsForEmptyRequest() throws Exception {
            call(List.of())
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items", hasSize(0)))
                    .andExpect(jsonPath("$.data.notFoundIds", hasSize(0)));
        }

        @Test
        void acceptsUpTo100Ids() throws Exception {
            call(randomIds(100)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.notFoundIds", hasSize(100)));
            expectError(call(randomIds(101)), 400, "TOO_MANY_IDS");
            // 중복을 빼기 전 개수로 센다
            expectError(call(Collections.nCopies(101, UUID.randomUUID().toString())), 400, "TOO_MANY_IDS");
        }

        @Test
        void rejectsMissingOrMalformedIds() throws Exception {
            for (String body : List.of("{}", "{\"userIds\":null}", "{\"userIds\":[null]}", "{\"userIds\":[\"\"]}",
                    "{\"userIds\":[\"not-a-uuid\"]}",
                    // 저장된 ID는 소문자라 대문자는 있는 사용자도 찾지 못한다. 조용히 notFoundIds로 보내지 않는다
                    "{\"userIds\":[\"3F2B8C1E-6D4A-4F0B-9A57-1C2D3E4F5A6B\"]}", "{\"userIds\":\"text\"}", "{")) {
                expectError(mockMvc.perform(batch(body).header(KEY_HEADER, KEY)), 400, "VALIDATION_ERROR");
            }
        }

        @Test
        void rejectsRequestWithoutValidKey() throws Exception {
            String body = body(List.of(save("요리왕", null, UserStatus.ACTIVE)));

            expectError(mockMvc.perform(batch(body)), 401, "UNAUTHORIZED");
            expectError(mockMvc.perform(batch(body).header(KEY_HEADER, "wrong")), 401, "UNAUTHORIZED");
            // 사용자 로그인 정보로는 내부 API를 부를 수 없다
            expectError(mockMvc.perform(batch(body).header("X-User-Id", "user-1")), 401, "UNAUTHORIZED");
        }

        @Test
        void internalKeyDoesNotOpenUserApi() throws Exception {
            expectError(mockMvc.perform(post("/api/v1/users/me").header(KEY_HEADER, KEY)), 401, "UNAUTHORIZED");
        }

        private ResultActions call(List<String> userIds) throws Exception {
            return mockMvc.perform(batch(body(userIds)).header(KEY_HEADER, KEY));
        }

        private String save(String nickname, String imageUrl, UserStatus status) {
            UserAccount user = new UserAccount(nickname);
            ReflectionTestUtils.setField(user, "profileImageUrl", imageUrl);
            ReflectionTestUtils.setField(user, "status", status);
            return users.save(user).getUserId();
        }
    }

    @Nested
    @SpringBootTest(properties = "INTERNAL_API_KEY=")
    @AutoConfigureMockMvc
    @ActiveProfiles("test")
    class WithoutKeyConfigured {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void rejectsEveryCall() throws Exception {
            String body = body(List.of(UUID.randomUUID().toString()));
            expectError(mockMvc.perform(batch(body)), 401, "UNAUTHORIZED");
            expectError(mockMvc.perform(batch(body).header(KEY_HEADER, "")), 401, "UNAUTHORIZED");
        }
    }

    private static List<String> randomIds(int count) {
        return IntStream.range(0, count).mapToObj(i -> UUID.randomUUID().toString()).toList();
    }

    private static void expectError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value(code));
    }
}
