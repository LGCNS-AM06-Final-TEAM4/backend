package com.yorijori.identity.client;

import com.yorijori.identity.domain.ProfileImageType;

public interface ProfileImageStorage {

    /**
     * 사진을 저장하고 화면에서 열 수 있는 주소를 돌려줍니다.
     *
     * @throws com.yorijori.common.exception.BusinessException 저장하지 못하면 SERVICE_UNAVAILABLE
     */
    String upload(byte[] content, ProfileImageType type);
}
