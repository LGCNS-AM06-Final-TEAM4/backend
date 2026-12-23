package com.yorijori.common.security;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Principal;
import org.springframework.http.HttpHeaders;
import org.springframework.beans.factory.annotation.Value;

/** 외부 요청은 Gateway가 JWT 검증 후 X-User-Id를 교체하며, 업무 서비스는 비공개망에서만 접근한다. */
public final class ServiceRequestAuth {
    public static final String INTERNAL_HEADER = "X-Internal-Key";
    private final String internalKey;

    public ServiceRequestAuth(@Value("${INTERNAL_API_KEY:}") String internalKey) {
        this.internalKey = internalKey;
    }

    public static String member(HttpServletRequest request) {
        String id = singleHeader(request, "X-User-Id");
        Principal principal = request.getUserPrincipal();
        if (principal != null) {
            if (id != null && !id.equals(principal.getName())) {
                throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
            }
            id = principal.getName();
        }
        if (id == null || id.isBlank() || id.length() > 64 || id.contains(",")
                || id.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        return id;
    }

    public void requireInternal(HttpServletRequest request) {
        String supplied = singleHeader(request, INTERNAL_HEADER);
        if (internalKey.isBlank() || supplied == null || !MessageDigest.isEqual(
                internalKey.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
    }

    public void setInternalKey(HttpHeaders headers) {
        if (internalKey.isBlank()) {
            throw new IllegalStateException("INTERNAL_API_KEY is missing");
        }
        headers.set(INTERNAL_HEADER, internalKey);
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) {
            return null;
        }
        String value = values.nextElement();
        if (values.hasMoreElements()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        return value;
    }
}
