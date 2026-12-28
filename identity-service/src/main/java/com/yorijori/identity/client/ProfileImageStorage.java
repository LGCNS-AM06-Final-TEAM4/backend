package com.yorijori.identity.client;

import com.yorijori.identity.domain.ProfileImageType;

public interface ProfileImageStorage {

    /**
     * 사진을 저장하고 화면에서 열 수 있는 주소를 돌려줍니다.
     *
     * @throws com.yorijori.common.exception.BusinessException 저장하지 못하면 SERVICE_UNAVAILABLE
     */
    String upload(byte[] content, ProfileImageType type);

    /**
     * 이 저장소에 올린 사진만 지웁니다. 소셜 로그인으로 받은 사진 주소는 무시하고, 지우지 못해도 예외를 던지지 않습니다.
     *
     * @return 지우지 못했으면 false. 지울 것이 없으면 true
     */
    boolean delete(String imageUrl);
}
