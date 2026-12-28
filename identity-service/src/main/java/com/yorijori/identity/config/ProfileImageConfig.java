package com.yorijori.identity.config;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.client.ProfileImageStorage;
import com.yorijori.identity.client.S3ProfileImageStorage;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

@Slf4j
@Configuration
@EnableConfigurationProperties(ProfileImageProperties.class)
public class ProfileImageConfig {

    /** 리전과 권한은 AWS SDK가 환경에서 찾습니다(ECS에서는 AWS_REGION과 태스크 역할). */
    @Bean
    ProfileImageStorage profileImageStorage(ProfileImageProperties properties) {
        if (!StringUtils.hasText(properties.bucket())) {
            log.warn("PROFILE_IMAGE_BUCKET이 없어 프로필 사진 변경은 503으로 응답합니다");
            return (content, type) -> {
                throw new BusinessException(CommonErrorCode.SERVICE_UNAVAILABLE, "지금은 사진을 바꿀 수 없어요");
            };
        }
        if (!StringUtils.hasText(properties.publicBaseUrl())) {
            throw new IllegalStateException("PROFILE_IMAGE_BUCKET을 쓰려면 PROFILE_IMAGE_PUBLIC_BASE_URL도 필요합니다");
        }
        S3Client s3 = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2)))
                .overrideConfiguration(o -> o.apiCallAttemptTimeout(Duration.ofSeconds(5))
                        .apiCallTimeout(Duration.ofSeconds(10)))
                .build();
        return new S3ProfileImageStorage(s3, properties);
    }
}
