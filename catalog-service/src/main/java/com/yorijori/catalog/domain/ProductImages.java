package com.yorijori.catalog.domain;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;

/** 대표 이미지와 갤러리를 순서대로 합친 목록. 같은 주소는 처음 하나만 남긴다. */
public record ProductImages(List<String> urls) {

    public static ProductImages of(String main, Collection<String> gallery) {
        var urls = new LinkedHashSet<String>();
        urls.add(main);
        urls.addAll(gallery);
        urls.removeIf(url -> url == null || url.isBlank());
        return new ProductImages(List.copyOf(urls));
    }

    /**
     * 주소 목록의 SHA-256. 주소나 순서가 바뀌면 값도 바뀌고 이미지가 없으면 null이다.
     * 주소가 그대로면 사진 파일만 바뀌어도 값은 같다. API-CAT-I01·I02·I03·I06이 같은 값을 준다.
     */
    public String version() {
        if (urls.isEmpty()) {
            return null;
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String url : urls) {
                digest.update(url.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0); // DB 문자열에 없는 값으로 주소 사이를 구분한다.
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
