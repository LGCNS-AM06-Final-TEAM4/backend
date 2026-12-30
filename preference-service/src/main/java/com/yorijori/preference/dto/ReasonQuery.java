package com.yorijori.preference.dto;

/** PREF-020 조회 조건. 원노출 토큰은 URL에 남지 않게 Origin-Token 헤더로만 받는다. */
public record ReasonQuery(String sessionId, String snapshotVersion) {
    public void validate(String productId) {
        if (!id(productId) || !id(sessionId) || snapshotVersion == null
                || !snapshotVersion.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
    }

    private static boolean id(String s) {
        return s != null && !s.isBlank() && s.length() <= 64 && s.indexOf(0) < 0;
    }
}
