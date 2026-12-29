package com.yorijori.identity.service;

import com.yorijori.identity.client.ProfileImageStorage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 탈퇴한 회원의 프로필 사진 파일을 지우고 결과를 기록합니다. */
@Slf4j
@Component
@RequiredArgsConstructor
class WithdrawalImageRemover {

    private final ProfileImageStorage imageStorage;
    private final WithdrawalResultService results;

    /** 탈퇴는 이미 저장됐으므로 예외를 던지지 않습니다. 결과를 기록하지 못해도 다음 재시도 때 다시 지웁니다. */
    void remove(String requestId, String imageUrl) {
        boolean deleted = false;
        try {
            deleted = imageStorage.delete(imageUrl);
        } catch (RuntimeException e) {
            log.error("프로필 사진 삭제 중 오류: requestId={}", requestId, e);
        }
        try {
            results.recordImageDelete(requestId, deleted);
        } catch (RuntimeException e) {
            log.error("프로필 사진 삭제 결과를 기록하지 못함: requestId={}, deleted={}", requestId, deleted, e);
        }
    }
}
