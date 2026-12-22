package com.yorijori.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BusinessExceptionTest {

    @Test
    void usesErrorCodeDefaultMessageWhenCustomMessageOmitted() {
        BusinessException exception = new BusinessException(CommonErrorCode.FORBIDDEN);

        assertThat(exception.getErrorCode()).isEqualTo(CommonErrorCode.FORBIDDEN);
        assertThat(exception.getMessage()).isEqualTo(CommonErrorCode.FORBIDDEN.message());
    }

    @Test
    void usesCustomMessageWhenProvided() {
        BusinessException exception = new BusinessException(CommonErrorCode.VERSION_CONFLICT, "다른 기기에서 먼저 수정했습니다.");

        assertThat(exception.getErrorCode()).isEqualTo(CommonErrorCode.VERSION_CONFLICT);
        assertThat(exception.getMessage()).isEqualTo("다른 기기에서 먼저 수정했습니다.");
    }

    @Test
    void fallsBackToDefaultMessageWhenCustomMessageIsBlank() {
        BusinessException exception = new BusinessException(CommonErrorCode.VALIDATION_ERROR, "   ");

        assertThat(exception.getMessage()).isEqualTo(CommonErrorCode.VALIDATION_ERROR.message());
    }

    @Test
    void rejectsNullErrorCode() {
        assertThatThrownBy(() -> new BusinessException(null))
                .isInstanceOf(NullPointerException.class);
    }
}
