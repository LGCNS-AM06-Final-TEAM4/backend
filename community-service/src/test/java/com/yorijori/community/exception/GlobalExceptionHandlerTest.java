package com.yorijori.community.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.community.config.ApiPaths;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(GlobalExceptionHandlerTest.FailingController.class)
class GlobalExceptionHandlerTest {

    @Autowired
    private MockMvc mockMvc;

    @ParameterizedTest
    @ValueSource(strings = {ApiPaths.FEEDS + "/no/such/path", ApiPaths.HASHTAGS + "/no/such/path"})
    void unknownPathReturnsCommonNotFound(String path) throws Exception {
        expectError(mockMvc.perform(get(path)), CommonErrorCode.NOT_FOUND);
    }

    @Test
    void businessExceptionKeepsStatusCodeAndMessage() throws Exception {
        mockMvc.perform(get("/test/business"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value(CommonErrorCode.CONFLICT.code()))
                .andExpect(jsonPath("$.error.message").value("이미 게시한 조합이에요"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/test/param", "/test/param?size=abc"})
    void missingOrMistypedParameterReturnsInvalidInput(String path) throws Exception {
        expectError(mockMvc.perform(get(path)), CommonErrorCode.INVALID_INPUT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"title\":\" \"}", "{broken"})
    void invalidBodyReturnsInvalidInput(String body) throws Exception {
        expectError(mockMvc.perform(post("/test/body").contentType(MediaType.APPLICATION_JSON).content(body)),
                CommonErrorCode.INVALID_INPUT);
    }

    @Test
    void unexpectedExceptionHidesInternalMessage() throws Exception {
        expectError(mockMvc.perform(get("/test/unexpected")), CommonErrorCode.INTERNAL_SERVER_ERROR);
    }

    // 변환기가 없는 것은 서버 문제라 400이 아니라 500이어야 한다
    @Test
    void missingConverterReturnsServerError() throws Exception {
        expectError(mockMvc.perform(get("/test/no-converter?target=abc")), CommonErrorCode.INTERNAL_SERVER_ERROR);
    }

    @Test
    void unsupportedMethodKeepsStatus() throws Exception {
        mockMvc.perform(post("/test/business")).andExpect(status().isMethodNotAllowed());
    }

    private static void expectError(ResultActions result, CommonErrorCode expected) throws Exception {
        result.andExpect(status().is(expected.status()))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.error.code").value(expected.code()))
                .andExpect(jsonPath("$.error.message").value(expected.message()));
    }

    record Body(@NotBlank String title) {
    }

    @RestController
    static class FailingController {

        @GetMapping("/test/business")
        void business() {
            throw new BusinessException(CommonErrorCode.CONFLICT, "이미 게시한 조합이에요");
        }

        @GetMapping("/test/param")
        void param(@RequestParam int size) {
        }

        @GetMapping("/test/no-converter")
        void noConverter(@RequestParam Runnable target) {
        }

        @PostMapping("/test/body")
        void body(@Valid @RequestBody Body body) {
        }

        @GetMapping("/test/unexpected")
        void unexpected() {
            throw new IllegalStateException("내부 사정");
        }
    }
}
