package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.HomeCommand;
import com.yorijori.preference.dto.HomeCommand.*;
import com.yorijori.preference.dto.ReasonQuery;
import com.yorijori.preference.service.HomeService;
import com.yorijori.preference.service.RecommendationReasonService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.DateTimeException;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/home")
public class HomeController {
    private final HomeService service;
    private final RecommendationReasonService reasons;

    @GetMapping("/categories")
    public ResponseEntity<?> categories(HttpServletRequest request) {
        return ok(service.categories(ServiceRequestAuth.member(request)));
    }

    @GetMapping("/unlock-status")
    public ResponseEntity<?> unlock(HttpServletRequest request) {
        return ok(service.unlock(ServiceRequestAuth.member(request)));
    }

    @GetMapping("/daily-summary")
    public ResponseEntity<?> summary(HttpServletRequest request) {
        return ok(service.summary(ServiceRequestAuth.member(request)));
    }

    @GetMapping("/cards")
    public ResponseEntity<?> cards(HttpServletRequest request) {
        String user = ServiceRequestAuth.member(request);
        Cards query;
        try {
            query = OnboardingController.INPUT.treeToValue(parameters(request), Cards.class);
            query.validate();
        } catch (JacksonException | IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ok(service.cards(user, query));
    }

    @GetMapping("/products")
    public ResponseEntity<?> products(HttpServletRequest request) {
        String user = ServiceRequestAuth.member(request);
        Products query;
        try {
            query = OnboardingController.INPUT.treeToValue(parameters(request), Products.class);
            query.validate();
        } catch (JacksonException | IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ok(service.products(user, query));
    }

    @GetMapping("/recommendation-reasons/{productId}")
    public ResponseEntity<?> reason(HttpServletRequest request, HttpServletResponse response,
                                    @PathVariable String productId) {
        // 오류 응답도 저장되지 않게 먼저 붙인다.
        response.setHeader("Cache-Control", "no-store");
        String user = ServiceRequestAuth.member(request);
        ReasonQuery query;
        try {
            query = OnboardingController.INPUT.treeToValue(parameters(request), ReasonQuery.class);
            query.validate(productId);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        var tokens = Collections.list(request.getHeaders("Origin-Token"));
        return ResponseEntity.ok(ApiResponse.ok(
                reasons.find(user, productId, query, tokens.size() == 1 ? tokens.get(0) : null)));
    }

    private JsonNode parameters(HttpServletRequest request) {
        var params = OnboardingController.INPUT.createObjectNode();
        request.getParameterMap().forEach((key, values) -> {
            if (values.length != 1) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
            String value = values[0];
            if ("restart".equals(key) && ("true".equals(value) || "false".equals(value)))
                params.put(key, Boolean.parseBoolean(value));
            else if ("size".equals(key) && value.matches("[0-9]{1,3}")) params.put(key, Integer.parseInt(value));
            else params.put(key, value);
        });
        return params;
    }

    @PutMapping(value = "/sessions/current/scope", consumes = "application/json")
    public ResponseEntity<?> scope(HttpServletRequest request, @RequestBody byte[] body) {
        return ok(service.command(ServiceRequestAuth.member(request), "SCOPE", parse(body, Scope.class)));
    }

    @PostMapping(value = "/impressions", consumes = "application/json")
    public ResponseEntity<?> impression(HttpServletRequest request, @RequestBody byte[] body) {
        return ok(service.command(ServiceRequestAuth.member(request), "IMPRESSION", parse(body, Impression.class)));
    }

    @PutMapping(value = "/unlock-status/modal-seen", consumes = "application/json")
    public ResponseEntity<?> modal(HttpServletRequest request, @RequestBody byte[] body) {
        String user = ServiceRequestAuth.member(request);
        Guide g = parse(body, Guide.class);
        if (g.action() != null) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        return ok(service.command(user, "FIRST_UNLOCK_MODAL", new Guide(g.commandId(), g.claimToken(), "SHOWN")));
    }

    @PutMapping(value = "/guides/{guideCode}", consumes = "application/json")
    public ResponseEntity<?> guide(HttpServletRequest request, @PathVariable String guideCode, @RequestBody byte[] body) {
        return ok(service.command(ServiceRequestAuth.member(request), guideCode, parse(body, Guide.class)));
    }

    private <T extends HomeCommand> T parse(byte[] body, Class<T> type) {
        try {
            var mapper = OnboardingController.INPUT;
            var tree = mapper.readTree(body);
            if (!tree.isObject()) throw new IllegalArgumentException();
            T command = mapper.treeToValue(tree, type);
            command.validate();
            return command;
        } catch (JacksonException | DateTimeException | IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
    }

    private ResponseEntity<?> ok(JsonNode data) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(ApiResponse.ok(data));
    }
}
