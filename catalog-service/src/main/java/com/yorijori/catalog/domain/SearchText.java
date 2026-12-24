package com.yorijori.catalog.domain;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

public final class SearchText {
    private static final Pattern SPACES = Pattern.compile("[\\p{Z}\\s]+", Pattern.UNICODE_CHARACTER_CLASS);
    private SearchText() {}

    public static String normalize(String value) {
        return value == null ? "" : SPACES.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC))
                .replaceAll(" ").strip().toLowerCase(Locale.ROOT);
    }

    public static String keyword(String value) {
        String normalized = normalize(value);
        if (value == null || value.codePointCount(0, value.length()) > 255 || normalized.isEmpty()
                || normalized.codePointCount(0, normalized.length()) > 255
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) && !Character.isWhitespace(c))) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return normalized;
    }

    // Java의 UTF-16 순서 대신 PostgreSQL COLLATE "C"와 같은 Unicode 코드 포인트 순서다.
    public static int compareIds(String left, String right) {
        var a = left.codePoints().iterator();
        var b = right.codePoints().iterator();
        while (a.hasNext() && b.hasNext()) {
            int result = Integer.compare(a.nextInt(), b.nextInt());
            if (result != 0) { return result; }
        }
        return Boolean.compare(a.hasNext(), b.hasNext());
    }
}
