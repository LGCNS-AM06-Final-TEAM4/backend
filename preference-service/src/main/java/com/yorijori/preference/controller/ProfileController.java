package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.ProfilePatch;
import com.yorijori.preference.dto.ProfileResponse;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.service.ProfileService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

@RestController
public class ProfileController {
    private final ProfileService service;
    private final ServiceRequestAuth auth;

    public ProfileController(ProfileService service, ServiceRequestAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    @GetMapping("/api/v1/preferences/me")
    public ResponseEntity<ApiResponse<ProfileResponse>> get(HttpServletRequest request) {
        return response(service.get(ServiceRequestAuth.member(request)));
    }

    @PatchMapping(value = "/api/v1/preferences/me", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<ProfileResponse>> patch(HttpServletRequest request, @RequestBody byte[] body) {
        String user = ServiceRequestAuth.member(request);
        String version = header(request, "If-Preference-Profile-Version");
        if (version == null) {
            throw new BusinessException(CommonErrorCode.PRECONDITION_REQUIRED);
        }
        String key = header(request, "Idempotency-Key");
        try {
            if (key == null || !UUID.fromString(key).toString().equalsIgnoreCase(key)
                    || !version.matches("[0-9]{1,19}")) {
                throw new IllegalArgumentException();
            }
            var tree = OnboardingController.INPUT.readTree(body);
            if (!tree.isObject() || tree.properties().stream().anyMatch(e -> e.getValue().isNull())) {
                throw new IllegalArgumentException();
            }
            var patch = OnboardingController.INPUT.treeToValue(tree, ProfilePatch.class);
            return response(service.patch(user, UUID.fromString(key), Long.parseLong(version), patch));
        } catch (IllegalArgumentException | JacksonException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }

    private String header(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements()) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        return value;
    }

    private ResponseEntity<ApiResponse<ProfileResponse>> response(ProfileResponse.Versioned profile) {
        return ResponseEntity.ok().header("Preference-Profile-Version", Long.toString(profile.version()))
                .header("Preference-Epoch", Long.toString(profile.epoch()))
                .header("Cache-Control", "no-store").body(ApiResponse.ok(profile.body()));
    }

    @GetMapping("/internal/v1/users/{userId}/allergens")
    public ResponseEntity<ApiResponse<ProfileResponse.Search>> allergens(@PathVariable String userId,
                                                                        HttpServletRequest request) {
        auth.requireInternal(request);
        try {
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(ApiResponse.ok(service.search(userId)));
        } catch (DataAccessException | TransactionException e) {
            // 트랜잭션 시작 실패는 서비스 밖에서 던져진다. 원인에는 SQL과 사용자 값이 있을 수 있어 넘기지 않는다.
            throw new BusinessException(OnboardingErrorCode.SAFETY_CONTEXT_NOT_READY);
        }
    }
}
