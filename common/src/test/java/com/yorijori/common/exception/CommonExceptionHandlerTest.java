package com.yorijori.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 서비스가 처리기를 만들지 않아도 common 의존성만으로 공통 형식이 적용되는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class CommonExceptionHandlerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void businessExceptionKeepsItsCodeAndMessage() throws Exception {
        expectError(mockMvc.perform(get("/business")), 409, "VERSION_CONFLICT")
                .andExpect(jsonPath("$.error.message").value("먼저 수정됐어요"));
    }

    @Test
    void invalidRequestsReturnValidationError() throws Exception {
        expectError(postJson("{\"name\":\" \"}"), 400, "VALIDATION_ERROR");
        expectError(postJson("{broken"), 400, "VALIDATION_ERROR");
        expectError(mockMvc.perform(get("/items/abc")), 400, "VALIDATION_ERROR");
        expectError(mockMvc.perform(get("/param")), 400, "VALIDATION_ERROR");
        expectError(mockMvc.perform(get("/header")), 400, "VALIDATION_ERROR");
    }

    @Test
    void unknownPathReturnsEndpointNotFound() throws Exception {
        expectError(mockMvc.perform(get("/no-such-path")), 404, "ENDPOINT_NOT_FOUND");
    }

    @Test
    void wrongMethodReturnsMethodNotAllowedWithAllowHeader() throws Exception {
        expectError(mockMvc.perform(post("/param")), 405, "METHOD_NOT_ALLOWED")
                .andExpect(header().string("Allow", containsString("GET")));
    }

    @Test
    void wrongContentTypeReturnsUnsupportedMediaType() throws Exception {
        expectError(mockMvc.perform(post("/items").contentType(MediaType.TEXT_PLAIN).content("x")),
                415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void unexpectedErrorHidesDetails() throws Exception {
        expectError(mockMvc.perform(get("/unexpected")), 500, "INTERNAL_ERROR")
                .andExpect(content().string(not(containsString("db password"))));
    }

    @Test
    void explicitStatusWithCommonCodeUsesThatCode() throws Exception {
        expectError(mockMvc.perform(get("/status/428")), 428, "PRECONDITION_REQUIRED");
        expectError(mockMvc.perform(get("/status/503")), 503, "SERVICE_UNAVAILABLE");
    }

    @Test
    void errorIsJsonEvenWhenClientDoesNotAcceptJson() throws Exception {
        expectError(mockMvc.perform(get("/business").accept(MediaType.TEXT_EVENT_STREAM)), 409, "VERSION_CONFLICT");
        expectError(mockMvc.perform(get("/unexpected").accept(MediaType.TEXT_EVENT_STREAM)), 500, "INTERNAL_ERROR");
    }

    @Test
    void responseStatusAnnotationKeepsDeclaredStatus() throws Exception {
        mockMvc.perform(get("/annotated")).andExpect(status().isNotFound());
    }

    // 보안 예외는 Spring Security 필터가 401·403으로 바꾸도록 그대로 던진다
    @Test
    void securityExceptionIsLeftToSpringSecurity() {
        assertThatThrownBy(() -> mockMvc.perform(get("/denied")))
                .hasRootCauseInstanceOf(AccessDeniedException.class);
    }

    @Test
    void serverSideBusinessExceptionIsLogged(CapturedOutput output) throws Exception {
        expectError(mockMvc.perform(get("/business-500")), 500, "INTERNAL_ERROR");
        assertThat(output).contains("remote call failed");
    }

    // 공통 코드가 없는 상태는 Spring 기본 응답을 그대로 둔다
    @Test
    void statusWithoutCommonCodeKeepsOriginalStatus() throws Exception {
        mockMvc.perform(get("/status/410")).andExpect(status().isGone());
    }

    private ResultActions postJson(String body) throws Exception {
        return mockMvc.perform(post("/items").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static ResultActions expectError(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error.code").value(code))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(TestController.class)
    static class TestApplication {
    }

    @RestController
    static class TestController {

        @GetMapping("/business")
        void business() {
            throw new BusinessException(CommonErrorCode.VERSION_CONFLICT, "먼저 수정됐어요");
        }

        @PostMapping("/items")
        void create(@Valid @RequestBody Item item) {
        }

        @GetMapping("/items/{id}")
        void item(@PathVariable long id) {
        }

        @GetMapping("/param")
        void param(@RequestParam String q) {
        }

        @GetMapping("/header")
        void header(@RequestHeader("X-Test") String value) {
        }

        @GetMapping("/unexpected")
        void unexpected() {
            throw new IllegalStateException("db password");
        }

        @GetMapping("/status/{status}")
        void status(@PathVariable int status) {
            throw new ResponseStatusException(HttpStatus.valueOf(status));
        }

        @GetMapping("/annotated")
        void annotated() {
            throw new AnnotatedException();
        }

        @GetMapping("/denied")
        void denied() {
            throw new AccessDeniedException("denied");
        }

        @GetMapping("/business-500")
        void business500() {
            throw new BusinessException(CommonErrorCode.INTERNAL_ERROR, null,
                    new IllegalStateException("remote call failed"));
        }
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    static class AnnotatedException extends RuntimeException {
    }

    record Item(@NotBlank String name) {
    }
}
