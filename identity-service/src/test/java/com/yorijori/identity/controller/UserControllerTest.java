package com.yorijori.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.security.TestJwtProperties;
import com.yorijori.identity.domain.OAuthProvider;
import com.yorijori.identity.domain.SocialAccount;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.repository.AuthSessionRepository;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.text.Normalizer;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserControllerTest extends TestJwtProperties {

    private static final String ME = "/api/v1/users/me";
    private static final String AVAILABILITY = "/api/v1/users/nickname-availability";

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
    void returnsMyProfile() throws Exception {
        String me = save("요리왕", "https://img.example/1.png", UserStatus.ACTIVE);
        save("다른사람", "https://img.example/2.png", UserStatus.ACTIVE);

        getMe(me)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data.userId").value(me))
                .andExpect(jsonPath("$.data.nickname").value("요리왕"))
                .andExpect(jsonPath("$.data.profileImageUrl").value("https://img.example/1.png"))
                .andExpect(jsonPath("$.data.provider").value("GOOGLE"));
    }

    @Test
    void returnsNullWhenProfileImageIsMissing() throws Exception {
        String me = save("요리왕", null, UserStatus.ACTIVE);

        String body = getMe(me).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        // 필드를 빼지 않고 null로 내려준다
        assertThat(body).contains("\"profileImageUrl\":null");
    }

    @Test
    void profileIsUnauthorizedForWithdrawnOrUnknownUser() throws Exception {
        String withdrawn = save("원래이름", "https://img.example/old.png", UserStatus.WITHDRAWN);

        expectError(getMe(withdrawn), 401, "UNAUTHORIZED")
                .andExpect(content().string(not(containsString("원래이름"))));
        expectError(getMe(UUID.randomUUID().toString()), 401, "UNAUTHORIZED");
        expectError(mockMvc.perform(get(ME)), 401, "UNAUTHORIZED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"요리", "Cook2026", "요리왕Cook123", "가나다라마바사아자차", "12"})
    void unusedNicknameInValidFormatIsAvailable(String nickname) throws Exception {
        expectAvailability(check(saveMe(), nickname), nickname, true, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "가", "가나다라마바사아자차카", "요리 왕", " 요리왕", "요리왕 ", "요리왕\n", "요리왕!",
            "요리_왕", "ㅋㅋ", "요리ㅋ", "ㅏㅏ", "料理", "요리😀", "１２"})
    void invalidFormatIsReportedWith200(String nickname) throws Exception {
        expectAvailability(check(saveMe(), nickname), nickname, false, "INVALID_FORMAT");
    }

    @Test
    void nicknameOfAnotherUserIsDuplicated() throws Exception {
        String me = saveMe();
        save("요리왕", null, UserStatus.ACTIVE);

        expectAvailability(check(me, "요리왕"), "요리왕", false, "DUPLICATED");
    }

    @Test
    void nicknameOfWithdrawnUserIsDuplicated() throws Exception {
        String me = saveMe();
        save("떠난사람", null, UserStatus.WITHDRAWN);

        expectAvailability(check(me, "떠난사람"), "떠난사람", false, "DUPLICATED");
    }

    @Test
    void myCurrentNicknameIsDuplicated() throws Exception {
        expectAvailability(check(saveMe(), "내닉네임"), "내닉네임", false, "DUPLICATED");
    }

    @Test
    void nicknameIsCaseSensitive() throws Exception {
        String me = saveMe();
        save("Cook", null, UserStatus.ACTIVE);

        expectAvailability(check(me, "cook"), "cook", true, null);
        expectAvailability(check(me, "Cook"), "Cook", false, "DUPLICATED");
    }

    /** macOS 파일 이름처럼 자모가 풀린 한글(NFD)도 화면에는 같은 글자로 보이므로 같은 닉네임으로 확인한다. */
    @Test
    void decomposedHangulIsCheckedAsComposed() throws Exception {
        String me = saveMe();
        save("요리왕", null, UserStatus.ACTIVE);

        expectAvailability(check(me, nfd("새이름")), "새이름", true, null);
        expectAvailability(check(me, nfd("내닉네임")), "내닉네임", false, "DUPLICATED");
        expectAvailability(check(me, nfd("요리왕")), "요리왕", false, "DUPLICATED");
    }

    @Test
    void missingNicknameIsValidationError() throws Exception {
        expectError(mockMvc.perform(get(AVAILABILITY).header("X-User-Id", saveMe())), 400, "VALIDATION_ERROR");
    }

    @Test
    void availabilityIsUnauthorizedForWithdrawnOrUnknownUser() throws Exception {
        String withdrawn = save("떠난사람", null, UserStatus.WITHDRAWN);

        expectError(check(withdrawn, "요리왕"), 401, "UNAUTHORIZED");
        expectError(check(UUID.randomUUID().toString(), "요리왕"), 401, "UNAUTHORIZED");
        expectError(mockMvc.perform(get(AVAILABILITY).queryParam("nickname", "요리왕")), 401, "UNAUTHORIZED");
    }

    private ResultActions getMe(String userId) throws Exception {
        return mockMvc.perform(get(ME).header("X-User-Id", userId));
    }

    private ResultActions check(String userId, String nickname) throws Exception {
        return mockMvc.perform(get(AVAILABILITY).queryParam("nickname", nickname).header("X-User-Id", userId));
    }

    private static String nfd(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD);
    }

    private String saveMe() {
        return save("내닉네임", null, UserStatus.ACTIVE);
    }

    private String save(String nickname, String imageUrl, UserStatus status) {
        UserAccount user = new UserAccount(nickname);
        ReflectionTestUtils.setField(user, "profileImageUrl", imageUrl);
        ReflectionTestUtils.setField(user, "status", status);
        users.save(user);
        socialAccounts.save(new SocialAccount(user, OAuthProvider.GOOGLE, "sub-" + user.getUserId()));
        return user.getUserId();
    }

    private static void expectAvailability(ResultActions result, String nickname, boolean available, String reason)
            throws Exception {
        result.andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data.nickname").value(nickname))
                .andExpect(jsonPath("$.data.available").value(available))
                .andExpect(jsonPath("$.data.reason").value(reason == null ? nullValue() : is(reason)));
    }

    private static ResultActions expectError(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value(code));
    }
}
