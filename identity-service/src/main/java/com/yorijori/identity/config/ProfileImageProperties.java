package com.yorijori.identity.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 프로필 사진을 저장할 S3 위치입니다.
 *
 * @param bucket        비어 있으면 사진을 저장하지 않고 503으로 응답합니다
 * @param prefix        버킷 안의 폴더. CloudFront로 공개하는 경로여야 합니다
 * @param publicBaseUrl 저장한 사진을 여는 주소의 앞부분(CloudFront)
 */
@ConfigurationProperties("identity.profile-image")
public record ProfileImageProperties(String bucket, String prefix, String publicBaseUrl) {
}
