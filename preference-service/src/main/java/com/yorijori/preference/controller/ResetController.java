package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.ResetRequest;
import com.yorijori.preference.dto.ResetResponse;
import com.yorijori.preference.service.ResetService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

@RestController
@RequiredArgsConstructor
public class ResetController {
    private final ResetService service;

    @PostMapping(value = "/api/v1/preferences/me/reset", consumes = "application/json")
    public ResponseEntity<ApiResponse<ResetResponse>> reset(HttpServletRequest request, @RequestBody byte[] body) {
        String user = ServiceRequestAuth.member(request);
        ResetRequest command;
        try {
            command = OnboardingController.INPUT.readValue(body, ResetRequest.class);
            if (command == null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException | JacksonException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.reset(user, command)));
    }
}
