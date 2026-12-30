package com.yorijori.community.domain;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** 검색어 정리. DB의 lower(normalize(값, NFKC))와 같은 기준이라 전각 문자와 대소문자를 구분하지 않는다. */
public final class SearchText {

    private static final Pattern SPACES = Pattern.compile("[\\p{Z}\\s]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern LEADING_HASHES = Pattern.compile("^[#\\s]+");

    private SearchText() {
    }

    /** 공백은 한 칸으로 줄이고 앞뒤를 자른다. 남는 글자가 없으면 null(조건 없음)이다. */
    public static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String text = SPACES.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)).replaceAll(" ")
                .strip().toLowerCase(Locale.ROOT);
        // PostgreSQL이 받지 못하는 NUL 같은 제어 문자
        if (text.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        return text.isEmpty() ? null : text;
    }

    /** 맨 앞의 #을 뗀다. */
    public static String normalizeHashtag(String value) {
        String text = normalize(value);
        return text == null ? null : normalize(LEADING_HASHES.matcher(text).replaceFirst(""));
    }
}
