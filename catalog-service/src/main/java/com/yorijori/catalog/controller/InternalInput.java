package com.yorijori.catalog.controller;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

final class InternalInput {
    private InternalInput() {}

    static String id(JsonNode node) {
        String value = node == null || !node.isString() ? null : node.stringValue();
        if (value == null || value.isBlank() || value.indexOf(0) >= 0
                || value.codePointCount(0, value.length()) > 64) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return value;
    }
}
