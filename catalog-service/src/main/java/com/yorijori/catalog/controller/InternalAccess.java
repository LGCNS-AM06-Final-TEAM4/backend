package com.yorijori.catalog.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class InternalAccess {
    private final byte[] expected;

    InternalAccess(@Value("${INTERNAL_API_KEY:}") String apiKey) {
        expected = apiKey.isBlank() ? null : apiKey.getBytes(StandardCharsets.UTF_8);
    }

    void require(HttpServletRequest request) {
        var headers = request.getHeaders("X-Internal-Key");
        if (expected == null || !headers.hasMoreElements()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        String supplied = headers.nextElement();
        if (headers.hasMoreElements() || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
    }
}
