package com.yorijori.catalog.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;

final class InternalAccess {
    private InternalAccess() {}

    static void require(HttpServletRequest request, String... roles) {
        var principal = request.getUserPrincipal();
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        }
        if (Arrays.stream(roles).noneMatch(request::isUserInRole)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
    }
}
