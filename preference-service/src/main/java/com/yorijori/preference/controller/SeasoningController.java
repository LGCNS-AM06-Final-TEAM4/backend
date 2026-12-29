package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.Seasonings;
import com.yorijori.preference.exception.SeasoningErrorCode;
import com.yorijori.preference.service.SeasoningService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;

@RestController
@RequiredArgsConstructor
public class SeasoningController {
    private static final String MINE = "/api/v1/preferences/me/seasonings";
    private final SeasoningService service;

    @GetMapping("/api/v1/seasonings")
    public ApiResponse<Seasonings.Search> search(HttpServletRequest request,
            @RequestParam(required = false) String keyword, @RequestParam(required = false) String category) {
        ServiceRequestAuth.member(request);
        return ApiResponse.ok(service.search(keyword, category));
    }

    @GetMapping(MINE)
    public ResponseEntity<ApiResponse<Seasonings>> get(HttpServletRequest request) {
        return response(service.get(ServiceRequestAuth.member(request)));
    }

    @PutMapping(value = MINE, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<Seasonings>> replace(HttpServletRequest request, @RequestBody byte[] body) {
        String user = ServiceRequestAuth.member(request);
        String match = required(request, "If-Match");
        String key = required(request, "Idempotency-Key");
        try {
            UUID id = UUID.fromString(key);
            if (!id.toString().equalsIgnoreCase(key) || !match.matches("\"(0|[1-9][0-9]{0,18})\"")) {
                throw new IllegalArgumentException();
            }
            long version = Long.parseLong(match.substring(1, match.length() - 1));
            var selection = OnboardingController.INPUT.readValue(body, Seasonings.Selection.class);
            return response(service.replace(user, id, version, selection));
        } catch (IllegalArgumentException | JacksonException e) {
            throw new BusinessException(SeasoningErrorCode.INVALID_SEASONING);
        }
    }

    private String required(HttpServletRequest request, String name) {
        var headers = request.getHeaders(name);
        if (!headers.hasMoreElements()) throw new BusinessException(CommonErrorCode.PRECONDITION_REQUIRED);
        String value = headers.nextElement();
        if (headers.hasMoreElements()) throw new BusinessException(SeasoningErrorCode.INVALID_SEASONING);
        return value;
    }

    private ResponseEntity<ApiResponse<Seasonings>> response(Seasonings.Versioned result) {
        var headers = ResponseEntity.ok().header("Cache-Control", "no-store").eTag("\"" + result.revision() + "\"");
        if (result.appliedRevision() != null) {
            headers.header("Applied-Pantry-Revision", result.appliedRevision().toString());
        }
        return headers.body(ApiResponse.ok(result.body()));
    }
}
