package com.yorijori.identity.client;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.config.ProfileImageProperties;
import com.yorijori.identity.domain.ProfileImageType;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

@Slf4j
@RequiredArgsConstructor
public class S3ProfileImageStorage implements ProfileImageStorage {

    /** 응답이 삭제를 기다리므로 짧게 둡니다. */
    private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(3);

    private final S3Client s3;
    private final ProfileImageProperties properties;

    /** 누구나 열 수 있는 주소이므로 회원 정보를 넣지 않습니다. 올릴 때마다 새 이름을 써서 CDN에 옛 사진이 남지 않습니다. */
    @Override
    public String upload(byte[] content, ProfileImageType type) {
        String key = properties.prefix() + "/" + UUID.randomUUID() + "." + type.extension();
        try {
            s3.putObject(request -> request.bucket(properties.bucket()).key(key).contentType(type.contentType()),
                    RequestBody.fromBytes(content));
        } catch (SdkException e) {
            throw new BusinessException(CommonErrorCode.SERVICE_UNAVAILABLE, "사진을 저장하지 못했어요. 잠시 후 다시 시도해 주세요", e);
        }
        return properties.publicBaseUrl() + "/" + key;
    }

    @Override
    public boolean delete(String imageUrl) {
        String folderUrl = properties.publicBaseUrl() + "/" + properties.prefix() + "/";
        if (!imageUrl.startsWith(folderUrl) || imageUrl.length() == folderUrl.length()) {
            return true;
        }
        String key = imageUrl.substring(properties.publicBaseUrl().length() + 1);
        try {
            s3.deleteObject(request -> request.bucket(properties.bucket()).key(key)
                    .overrideConfiguration(o -> o.apiCallTimeout(DELETE_TIMEOUT)));
            return true;
        } catch (SdkException e) {
            log.warn("프로필 사진을 지우지 못했습니다. key={}", key, e);
            return false;
        }
    }
}
