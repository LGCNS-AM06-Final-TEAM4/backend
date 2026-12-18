package com.yorijori.common.response;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.exception.ErrorResponse;
import org.junit.jupiter.api.Test;

class ApiResponseTest {

    @Test
    void okWithoutDataCreatesSuccessEnvelope() {
        ApiResponse<Void> response = ApiResponse.ok();

        assertThat(response.success()).isTrue();
        assertThat(response.data()).isNull();
        assertThat(response.error()).isNull();
        assertThat(response.timestamp()).isNotNull();
    }

    @Test
    void okWithDataCarriesPayload() {
        ApiResponse<String> response = ApiResponse.ok("yorijori");

        assertThat(response.success()).isTrue();
        assertThat(response.data()).isEqualTo("yorijori");
        assertThat(response.error()).isNull();
        assertThat(response.timestamp()).isNotNull();
    }

    @Test
    void errorWithErrorCodePopulatesErrorDetails() {
        ApiResponse<Void> response = ApiResponse.error(CommonErrorCode.NOT_FOUND);

        assertThat(response.success()).isFalse();
        assertThat(response.data()).isNull();
        assertThat(response.error()).isEqualTo(
                new ErrorResponse(CommonErrorCode.NOT_FOUND.code(), CommonErrorCode.NOT_FOUND.message())
        );
        assertThat(response.timestamp()).isNotNull();
    }

    @Test
    void errorWithCustomMessageOverridesDefaultMessage() {
        ApiResponse<Void> response = ApiResponse.error(CommonErrorCode.INVALID_INPUT, "수량은 1 이상이어야 합니다.");

        assertThat(response.success()).isFalse();
        assertThat(response.error().code()).isEqualTo("COMMON_400");
        assertThat(response.error().message()).isEqualTo("수량은 1 이상이어야 합니다.");
    }
}
