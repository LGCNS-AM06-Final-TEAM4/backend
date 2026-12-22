package com.yorijori.common.exception;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class CommonErrorCodeTest {

    @Test
    void activeCodesMatchAgreedNamesAndStatuses() {
        assertThat(codesAndStatuses(code -> !isDeprecated(code))).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("VALIDATION_ERROR", 400),
                Map.entry("UNAUTHORIZED", 401),
                Map.entry("FORBIDDEN", 403),
                Map.entry("ENDPOINT_NOT_FOUND", 404),
                Map.entry("METHOD_NOT_ALLOWED", 405),
                Map.entry("COMMAND_IN_PROGRESS", 409),
                Map.entry("VERSION_CONFLICT", 409),
                Map.entry("UNSUPPORTED_MEDIA_TYPE", 415),
                Map.entry("COMMAND_PAYLOAD_MISMATCH", 422),
                Map.entry("PRECONDITION_REQUIRED", 428),
                Map.entry("INTERNAL_ERROR", 500),
                Map.entry("SERVICE_UNAVAILABLE", 503)));
    }

    @Test
    void activeCodesUseEnumNameAsResponseCode() {
        assertThat(CommonErrorCode.values())
                .filteredOn(code -> !isDeprecated(code))
                .allSatisfy(code -> assertThat(code.code()).isEqualTo(code.name()));
    }

    // 각 서비스가 새 이름으로 옮길 때까지 옛 이름과 응답 값을 그대로 유지한다
    @Test
    void deprecatedCodesKeepOldResponseCodes() {
        assertThat(codesAndStatuses(CommonErrorCodeTest::isDeprecated)).containsExactlyInAnyOrderEntriesOf(Map.of(
                "COMMON_400", 400,
                "COMMON_404", 404,
                "COMMON_409", 409,
                "COMMON_500", 500));
    }

    private static Map<String, Integer> codesAndStatuses(Predicate<CommonErrorCode> filter) {
        return Arrays.stream(CommonErrorCode.values())
                .filter(filter)
                .collect(Collectors.toMap(CommonErrorCode::code, CommonErrorCode::status));
    }

    private static boolean isDeprecated(CommonErrorCode code) {
        try {
            return CommonErrorCode.class.getField(code.name()).isAnnotationPresent(Deprecated.class);
        } catch (NoSuchFieldException e) {
            throw new AssertionError(e);
        }
    }
}
