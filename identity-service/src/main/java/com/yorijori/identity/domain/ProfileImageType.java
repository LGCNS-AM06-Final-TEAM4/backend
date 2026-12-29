package com.yorijori.identity.domain;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/** 프로필 사진으로 받는 형식입니다. 확장자와 Content-Type은 바꿔 보낼 수 있어 파일 앞부분으로 구분합니다. */
public enum ProfileImageType {

    PNG("89504e470d0a1a0a", "image/png", "png"),
    JPEG("ffd8ff", "image/jpeg", "jpg");

    private final byte[] signature;
    private final String contentType;
    private final String extension;

    ProfileImageType(String signature, String contentType, String extension) {
        this.signature = HexFormat.of().parseHex(signature);
        this.contentType = contentType;
        this.extension = extension;
    }

    public static Optional<ProfileImageType> detect(byte[] content) {
        return Arrays.stream(values())
                .filter(type -> content.length >= type.signature.length
                        && Arrays.equals(content, 0, type.signature.length, type.signature, 0, type.signature.length))
                .findFirst();
    }

    public String contentType() {
        return contentType;
    }

    public String extension() {
        return extension;
    }
}
