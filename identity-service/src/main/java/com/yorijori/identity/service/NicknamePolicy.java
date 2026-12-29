package com.yorijori.identity.service;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** 기본 닉네임 생성과 사용자 입력 확인이 함께 쓰는 닉네임 규칙입니다. */
final class NicknamePolicy {

    static final int MIN_LENGTH = 2;
    static final int MAX_LENGTH = 10;

    // 자음·모음만 쓴 글자(ㅋㅋ)는 허용하지 않습니다.
    private static final String ALLOWED_CHARACTERS = "가-힣a-zA-Z0-9";
    private static final Pattern FORMAT =
            Pattern.compile("[" + ALLOWED_CHARACTERS + "]{" + MIN_LENGTH + "," + MAX_LENGTH + "}");
    private static final Pattern DISALLOWED = Pattern.compile("[^" + ALLOWED_CHARACTERS + "]");

    private NicknamePolicy() {
    }

    /** 자모가 풀린 한글(NFD)을 저장된 닉네임과 같은 형태(NFC)로 바꿉니다. */
    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    static boolean isValid(String nickname) {
        return FORMAT.matcher(nickname).matches();
    }

    static String removeDisallowed(String value) {
        return DISALLOWED.matcher(value).replaceAll("");
    }
}
