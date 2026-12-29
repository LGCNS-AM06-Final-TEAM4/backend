package com.yorijori.identity.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.client.ProfileImageStorage;
import com.yorijori.identity.domain.ProfileImageType;
import org.junit.jupiter.api.Test;

class ProfileImageConfigTest {

    private final ProfileImageConfig config = new ProfileImageConfig();

    /** 로컬처럼 버킷이 없어도 서비스는 켜지고, 사진 변경만 503이다. */
    @Test
    void withoutBucketUploadIsUnavailable() {
        ProfileImageStorage storage = config.profileImageStorage(new ProfileImageProperties("", "images/profile", ""));

        assertThatThrownBy(() -> storage.upload(new byte[] {1}, ProfileImageType.PNG))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.SERVICE_UNAVAILABLE));
    }

    /** 지웠다고 답하면 재시도가 끝나 버려, 버킷 설정을 고쳐도 사진이 남는다. */
    @Test
    void withoutBucketDeleteIsReportedAsFailure() {
        ProfileImageStorage storage = config.profileImageStorage(new ProfileImageProperties("", "images/profile", ""));

        assertThat(storage.delete("https://cdn.example/images/profile/a.png")).isFalse();
    }

    @Test
    void bucketWithoutPublicUrlFailsAtStartup() {
        assertThatThrownBy(() -> config.profileImageStorage(new ProfileImageProperties("bucket", "images/profile", "")))
                .hasMessageContaining("PROFILE_IMAGE_PUBLIC_BASE_URL");
    }
}
