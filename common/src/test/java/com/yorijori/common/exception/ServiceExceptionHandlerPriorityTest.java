package com.yorijori.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yorijori.common.response.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 서비스에 이미 처리기가 있으면 그쪽이 먼저이고, 서비스가 처리하지 않는 예외만 common이 맡는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
class ServiceExceptionHandlerPriorityTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ApplicationContext context;

    @Test
    void serviceHandlerWinsOverCommonHandler() throws Exception {
        assertThat(context.getBean(CommonExceptionHandler.class)).isNotNull();
        mockMvc.perform(get("/business"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.message").value("서비스 처리기"));
    }

    @Test
    void commonHandlerCoversWhatServiceDoesNotHandle() throws Exception {
        mockMvc.perform(get("/no-such-path"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ENDPOINT_NOT_FOUND"));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({TestController.class, ServiceHandler.class})
    static class TestApplication {
    }

    @RestController
    static class TestController {

        @GetMapping("/business")
        void business() {
            throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
        }
    }

    // 실제 서비스들처럼 @Order 없이 둔다
    @RestControllerAdvice
    static class ServiceHandler {

        @ExceptionHandler(BusinessException.class)
        ResponseEntity<ApiResponse<Void>> handle(BusinessException e) {
            return ResponseEntity.status(e.getErrorCode().status())
                    .body(ApiResponse.error(e.getErrorCode(), "서비스 처리기"));
        }
    }
}
