package com.yorijori.preference.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.SwipeCommand;
import com.yorijori.preference.dto.SwipeCommand.Operation;
import com.yorijori.preference.service.SwipeService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(value = "/api/v1/home", consumes = "application/json")
public class SwipeController {
    private final SwipeService service;

    public SwipeController(SwipeService service) {
        this.service = service;
    }

    @PostMapping("/swipes")
    public ResponseEntity<ApiResponse<JsonNode>> swipe(HttpServletRequest request, @RequestBody byte[] body) {
        return execute(request, body, Operation.SWIPE);
    }

    @PostMapping("/swipes/undo")
    public ResponseEntity<ApiResponse<JsonNode>> undo(HttpServletRequest request, @RequestBody byte[] body) {
        return execute(request, body, Operation.UNDO);
    }

    @PostMapping("/dislike-feedbacks")
    public ResponseEntity<ApiResponse<JsonNode>> feedback(HttpServletRequest request, @RequestBody byte[] body) {
        return execute(request, body, Operation.FEEDBACK);
    }

    @PostMapping("/sessions/current/advance")
    public ResponseEntity<ApiResponse<JsonNode>> advance(HttpServletRequest request, @RequestBody byte[] body) {
        return execute(request, body, Operation.ADVANCE);
    }

    private ResponseEntity<ApiResponse<JsonNode>> execute(HttpServletRequest request, byte[] body, Operation op) {
        String user = ServiceRequestAuth.member(request);
        SwipeCommand command;
        try {
            var tree = OnboardingController.INPUT.readTree(body);
            if (!tree.isObject() || tree.properties().stream().anyMatch(e -> e.getValue().isNull()
                    || (!e.getValue().isString() && !e.getKey().equals("semanticIds")))) {
                throw new IllegalArgumentException();
            }
            command = OnboardingController.INPUT.treeToValue(tree, SwipeCommand.class);
            command.validate(op);
        } catch (IllegalArgumentException | JacksonException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        var result = service.execute(user, op, command);
        return ResponseEntity.status(result.status()).header("Cache-Control", "no-store")
                .body(ApiResponse.ok(result.body()));
    }
}
