package com.yorijori.common.response;

import static org.assertj.core.api.Assertions.assertThat;

import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.exception.ErrorResponse;
import java.lang.reflect.RecordComponent;
import org.junit.jupiter.api.Test;

class ApiResponseTest {

    @Test
    void exposesOnlySuccessDataAndError() {
        assertThat(ApiResponse.class.getRecordComponents())
                .extracting(RecordComponent::getName)
                .containsExactly("success", "data", "error");
    }

    @Test
    void okWithoutDataCreatesSuccessEnvelope() {
        ApiResponse<Void> response = ApiResponse.ok();

        assertThat(response.success()).isTrue();
        assertThat(response.data()).isNull();
        assertThat(response.error()).isNull();
    }

    @Test
    void okWithDataCarriesPayload() {
        ApiResponse<String> response = ApiResponse.ok("yorijori");

        assertThat(response.success()).isTrue();
        assertThat(response.data()).isEqualTo("yorijori");
        assertThat(response.error()).isNull();
    }

    @Test
    void errorWithErrorCodePopulatesErrorDetails() {
        ApiResponse<Void> response = ApiResponse.error(CommonErrorCode.ENDPOINT_NOT_FOUND);

        assertThat(response.success()).isFalse();
        assertThat(response.data()).isNull();
        assertThat(response.error()).isEqualTo(
                new ErrorResponse(CommonErrorCode.ENDPOINT_NOT_FOUND.code(), CommonErrorCode.ENDPOINT_NOT_FOUND.message())
        );
    }

    @Test
    void errorWithCustomMessageOverridesDefaultMessage() {
        ApiResponse<Void> response = ApiResponse.error(CommonErrorCode.VALIDATION_ERROR, "수량은 1 이상이어야 합니다.");

        assertThat(response.success()).isFalse();
        assertThat(response.error().code()).isEqualTo("VALIDATION_ERROR");
        assertThat(response.error().message()).isEqualTo("수량은 1 이상이어야 합니다.");
    }
}
