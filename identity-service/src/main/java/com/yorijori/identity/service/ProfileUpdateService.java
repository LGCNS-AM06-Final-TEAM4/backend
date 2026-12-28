package com.yorijori.identity.service;

import com.yorijori.common.event.EventOutbox;
import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.client.ProfileImageStorage;
import com.yorijori.identity.domain.ProfileImageType;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.dto.ProfileUpdateResponse;
import com.yorijori.identity.exception.UserErrorCode;
import com.yorijori.identity.repository.UserAccountRepository;
import java.time.Instant;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** API-ID-006 내 프로필 수정. 바뀐 프로필과 EVT-004(프로필 변경)를 한 트랜잭션으로 저장합니다. */
@Service
@RequiredArgsConstructor
public class ProfileUpdateService {

    private static final String PROFILE_CHANGED = "ProfileChanged";

    private final UserAccountRepository users;
    private final ProfileImageStorage imageStorage;
    private final EventOutbox outbox;
    private final TransactionTemplate transaction;

    /**
     * 사진을 올리는 동안 DB 연결을 잡고 있지 않도록 저장할 때만 트랜잭션을 엽니다.
     *
     * @param nicknameInput 보내지 않았으면 null. 지금 쓰는 닉네임이면 바꾸지 않은 것으로 봅니다
     * @param image         보내지 않았으면 null
     */
    public ProfileUpdateResponse update(String userId, String nicknameInput, byte[] image) {
        UserAccount user = users.findById(userId)
                .filter(found -> found.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(ProfileUpdateService::unauthorized);
        String nickname = changedNickname(user, nicknameInput);
        ProfileImageType imageType = image == null ? null : ProfileImageType.detect(image)
                .orElseThrow(ProfileUpdateService::notAllowedImage);
        byte[] cleaned = image == null ? null : ProfileImageCleaner.clean(image, imageType)
                .orElseThrow(ProfileUpdateService::notAllowedImage);
        if (nickname == null && image == null) {
            throw new BusinessException(UserErrorCode.NO_CHANGES);
        }
        if (nickname != null && users.existsByNicknameAndUserIdNot(nickname, userId)) {
            throw new BusinessException(UserErrorCode.NICKNAME_DUPLICATED);
        }
        String imageUrl = image == null ? null : imageStorage.upload(cleaned, imageType);
        return transaction.execute(status -> save(userId, nickname, imageUrl));
    }

    private static String changedNickname(UserAccount user, String input) {
        if (input == null) {
            return null;
        }
        String nickname = NicknamePolicy.normalize(input);
        if (!NicknamePolicy.isValid(nickname)) {
            throw new BusinessException(UserErrorCode.INVALID_NICKNAME_FORMAT);
        }
        return nickname.equals(user.getNickname()) ? null : nickname;
    }

    private ProfileUpdateResponse save(String userId, String nickname, String imageUrl) {
        UserAccount user = users.findByUserIdAndStatus(userId, UserStatus.ACTIVE)
                .orElseThrow(ProfileUpdateService::unauthorized);
        long before = user.getVersion();
        user.changeProfile(nickname, imageUrl);
        try {
            users.flush();
        } catch (DataIntegrityViolationException e) {
            // 중복 확인과 저장 사이에 다른 회원이 같은 닉네임을 저장한 경우입니다.
            throw new BusinessException(UserErrorCode.NICKNAME_DUPLICATED);
        }
        if (user.getVersion() == before) {
            // 같은 요청이 두 번 와서 앞의 요청이 이미 저장한 경우입니다.
            return ProfileUpdateResponse.from(user);
        }
        Instant changedAt = Instant.now();
        outbox.append(PROFILE_CHANGED, "User", userId, user.getVersion(), "1", changedAt.atOffset(ZoneOffset.UTC),
                new ProfileChanged(userId, changedAt.toString()));
        return ProfileUpdateResponse.from(user);
    }

    private static BusinessException unauthorized() {
        return new BusinessException(CommonErrorCode.UNAUTHORIZED);
    }

    private static BusinessException notAllowedImage() {
        return new BusinessException(UserErrorCode.IMAGE_TYPE_NOT_ALLOWED);
    }

    /** 개인정보는 담지 않습니다. 받는 서비스가 API-ID-I01로 조회합니다. */
    private record ProfileChanged(String userId, String changedAt) {
    }
}
