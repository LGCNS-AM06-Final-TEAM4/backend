package com.yorijori.preference.controller;

import static com.yorijori.preference.dto.WishCommand.Operation.*;
import static com.yorijori.preference.exception.WishErrorCode.*;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.common.response.ApiResponse;
import com.yorijori.common.security.ServiceRequestAuth;
import com.yorijori.preference.dto.WishCommand;
import com.yorijori.preference.dto.WishCommand.Target;
import com.yorijori.preference.service.WishService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/wishes")
@RequiredArgsConstructor
public class WishController {
    private final WishService service;

    @PutMapping("/{productId}")
    public ResponseEntity<ApiResponse<JsonNode>> add(HttpServletRequest request, @PathVariable String productId) {
        return change(request, WISH_ADD, List.of(new Target(productId,null,null)));
    }

    @DeleteMapping("/{productId}")
    public ResponseEntity<ApiResponse<JsonNode>> remove(HttpServletRequest request, @PathVariable String productId) {
        return change(request, WISH_REMOVE, List.of(Target.fromTag(productId,header(request,"If-Match"))));
    }

    @PostMapping(value = "/batch-delete", consumes = "application/json")
    public ResponseEntity<ApiResponse<JsonNode>> batch(HttpServletRequest request, @RequestBody(required=false) byte[] body) {
        WishCommand.Selection selection;
        try {
            selection = body == null ? null : OnboardingController.INPUT.readValue(body, WishCommand.Selection.class);
        } catch (JacksonException e) {
            throw new BusinessException(INVALID_SELECTION);
        }
        return change(request, WISH_BATCH_REMOVE, selection == null ? null : selection.targets());
    }

    @GetMapping("/status")
    public ResponseEntity<ApiResponse<JsonNode>> status(HttpServletRequest request) {
        String user = ServiceRequestAuth.member(request);
        var params = request.getParameterValues("productIds");
        if (params == null) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        var ids = Arrays.stream(params).flatMap(p -> Arrays.stream(p.split(",",-1))).toList();
        if (ids.size() > 50) throw new BusinessException(TOO_MANY_IDS);
        if (!ids.stream().allMatch(WishCommand::validId)) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        return ok(service.status(user, ids.stream().distinct().toList()));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<JsonNode>> list(HttpServletRequest request,
            @RequestParam(required=false) String categoryId, @RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="20") String size) {
        String user = ServiceRequestAuth.member(request);
        long limit = WishCommand.number(size);
        if (limit < 1 || limit > 100 || (categoryId != null && !WishCommand.validId(categoryId))) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return ok(service.list(user, "ALL".equals(categoryId) ? null : categoryId, cursor, (int) limit));
    }

    private ResponseEntity<ApiResponse<JsonNode>> change(HttpServletRequest request, WishCommand.Operation op,
                                                          List<Target> targets) {
        String user = ServiceRequestAuth.member(request);
        return ok(service.change(user, WishCommand.create(header(request,"Idempotency-Key"),
                header(request,"Preference-Epoch"), op, targets)));
    }

    private String header(HttpServletRequest request, String name) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        return values.get(0);
    }

    private ResponseEntity<ApiResponse<JsonNode>> ok(JsonNode body) {
        return ResponseEntity.ok().header("Cache-Control","no-store").body(ApiResponse.ok(body));
    }
}
