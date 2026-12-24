package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.CombinationContext.ErrorBody;
import com.yorijori.preference.service.CombinationContextService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;

@RestController
@Slf4j
@RequiredArgsConstructor
public class CombinationContextController {
    private final ServiceRequestAuth auth;
    private final CombinationContextService service;

    @GetMapping("/internal/v1/preferences/users/{userId}/combination-context")
    public ResponseEntity<?> get(@PathVariable String userId, HttpServletRequest request) {
        try {
            auth.requireInternal(request);
        } catch (BusinessException e) {
            return error(401, "UNAUTHORIZED", "내부 인증이 필요합니다.");
        }
        if (userId.isBlank() || userId.length() > 64 || userId.contains(",")
                || userId.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            return error(400, "VALIDATION_ERROR", "사용자 ID를 확인하세요.");
        }
        if (request.getHeader("X-User-Id") != null || request.getUserPrincipal() != null) {
            try {
                if (!userId.equals(ServiceRequestAuth.member(request))) return forbidden();
            } catch (BusinessException e) {
                return forbidden();
            }
        }
        var result = service.read(userId);
        if (result.isEmpty()) return error(404, "ACCOUNT_NOT_AVAILABLE", "사용 가능한 계정이 없습니다.");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("Preference-Profile-Version", result.get().profileVersion()).body(result.get().body());
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class, IllegalStateException.class,
            IllegalArgumentException.class, ArithmeticException.class, JacksonException.class})
    ResponseEntity<ErrorBody> unavailable(Exception failure) {
        var response = error(503, "CONTEXT_NOT_READY", "취향 정보를 확인할 수 없습니다.");
        // SQL, 원문, 사용자 식별자가 포함될 수 있는 예외 메시지와 스택은 기록하지 않는다.
        String reason = failure instanceof CombinationContextService.NotReady e ? e.reason().name()
                : failure.getClass().getSimpleName();
        log.warn("CONTEXT_NOT_READY traceId={} reason={}", response.getBody().traceId(), reason);
        return response;
    }

    private ResponseEntity<ErrorBody> forbidden() {
        return error(403, "FORBIDDEN", "대상 사용자에 대한 권한이 없습니다.");
    }

    private ResponseEntity<ErrorBody> error(int status, String code, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new ErrorBody("1.0", code, message, status == 503, UUID.randomUUID().toString()));
    }
}
