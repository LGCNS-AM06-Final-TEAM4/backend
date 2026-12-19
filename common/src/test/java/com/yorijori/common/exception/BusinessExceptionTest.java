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
        BusinessException exception = new BusinessException(CommonErrorCode.CONFLICT, "이미 등록된 이메일입니다.");

        assertThat(exception.getErrorCode()).isEqualTo(CommonErrorCode.CONFLICT);
        assertThat(exception.getMessage()).isEqualTo("이미 등록된 이메일입니다.");
    }

    @Test
    void fallsBackToDefaultMessageWhenCustomMessageIsBlank() {
        BusinessException exception = new BusinessException(CommonErrorCode.INVALID_INPUT, "   ");

        assertThat(exception.getMessage()).isEqualTo(CommonErrorCode.INVALID_INPUT.message());
    }

    @Test
    void rejectsNullErrorCode() {
        assertThatThrownBy(() -> new BusinessException(null))
                .isInstanceOf(NullPointerException.class);
    }
}
