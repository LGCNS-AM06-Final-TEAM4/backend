package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.HouseholdSize;
import com.yorijori.preference.service.HouseholdSizeService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

@RestController
@RequiredArgsConstructor
public class HouseholdSizeController {
    private final ServiceRequestAuth auth;
    private final HouseholdSizeService service;

    @PatchMapping(value = "/internal/v1/users/{userId}/household-size", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<HouseholdSize>> change(@PathVariable String userId, HttpServletRequest request,
            @RequestBody(required = false) byte[] body) {
        auth.requireInternal(request);
        checkUser(userId, request);
        String version = header(request, "If-Preference-Profile-Version");
        if (version == null) throw new BusinessException(CommonErrorCode.PRECONDITION_REQUIRED);
        String key = header(request, "Idempotency-Key");
        if (key == null || body == null || !version.matches("0|[1-9][0-9]{0,18}")) throw invalid();
        try {
            UUID id = UUID.fromString(key);
            if (!id.toString().equalsIgnoreCase(key)) throw invalid();
            var applied = service.change(userId, id, Long.parseLong(version), command(body));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .header("Preference-Profile-Version", Long.toString(applied.version()))
                    .body(ApiResponse.ok(new HouseholdSize(applied.householdSize())));
        } catch (IllegalArgumentException | JacksonException e) {
            throw invalid();
        }
    }

    /** 두 입력 방식 중 하나만 받는다. 모르는 필드나 문자열·소수 인원을 짐작해서 바꾸지 않는다. */
    private static HouseholdSize.Command command(byte[] body) {
        var tree = OnboardingController.INPUT.readTree(body);
        if (!tree.isObject() || tree.size() != 1) throw invalid();
        var headcount = tree.path("headcount");
        if (headcount.isIntegralNumber() && headcount.canConvertToInt()) {
            return new HouseholdSize.Command(headcount.intValue());
        }
        var useDefault = tree.path("useOnboardingDefault");
        if (useDefault.isBoolean() && useDefault.booleanValue()) return new HouseholdSize.Command(null);
        throw invalid();
    }

    private static void checkUser(String user, HttpServletRequest request) {
        if (user.isBlank() || user.length() > 64 || user.contains(",")
                || user.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw invalid();
        }
        // 내부 키만으로 호출할 수 있다. 회원 정보가 함께 오면 대상과 같아야 한다.
        if (request.getHeader("X-User-Id") == null && request.getUserPrincipal() == null) return;
        try {
            if (user.equals(ServiceRequestAuth.member(request))) return;
        } catch (BusinessException e) {
            // 회원 정보가 잘못된 경우도 대상 불일치로 응답한다.
        }
        throw new BusinessException(CommonErrorCode.FORBIDDEN);
    }

    private static String header(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements()) throw invalid();
        return value;
    }

    private static BusinessException invalid() {
        return new BusinessException(CommonErrorCode.VALIDATION_ERROR);
    }
}
