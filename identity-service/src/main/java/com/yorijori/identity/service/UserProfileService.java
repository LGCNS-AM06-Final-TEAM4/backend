package com.yorijori.identity.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.domain.UserStatus;
import com.yorijori.identity.dto.MyProfileResponse;
import com.yorijori.identity.dto.NicknameAvailabilityResponse;
import com.yorijori.identity.dto.NicknameAvailabilityResponse.Reason;
import com.yorijori.identity.dto.UserBatchResponse;
import com.yorijori.identity.exception.UserErrorCode;
import com.yorijori.identity.repository.SocialAccountRepository;
import com.yorijori.identity.repository.UserAccountRepository;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UserProfileService {

    private static final int MAX_BATCH_SIZE = 100;

    // 자음·모음만 쓴 글자(ㅋㅋ)는 허용하지 않습니다. 기본 닉네임을 만드는 NicknameGenerator와 같은 기준입니다.
    private static final Pattern NICKNAME_FORMAT = Pattern.compile("[가-힣a-zA-Z0-9]{2,10}");

    private final UserAccountRepository users;
    private final SocialAccountRepository socialAccounts;

    @Transactional(readOnly = true)
    public MyProfileResponse findMyProfile(String userId) {
        return socialAccounts.findFirstByUserUserIdOrderByCreatedAt(userId)
                .filter(account -> account.getUser().getStatus() == UserStatus.ACTIVE)
                .map(MyProfileResponse::from)
                .orElseThrow(UserProfileService::unauthorized);
    }

    /** 탈퇴한 회원의 닉네임도 중복으로 봅니다. 지금 쓰는 내 닉네임은 사용할 수 있다고 응답합니다. */
    @Transactional(readOnly = true)
    public NicknameAvailabilityResponse checkNickname(String userId, String input) {
        // 자모가 풀린 한글(NFD)이 와도 저장된 닉네임과 같은 형태(NFC)로 비교합니다.
        String nickname = Normalizer.normalize(input, Normalizer.Form.NFC);
        UserAccount me = users.findById(userId)
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(UserProfileService::unauthorized);
        if (!NICKNAME_FORMAT.matcher(nickname).matches()) {
            return NicknameAvailabilityResponse.unavailable(nickname, Reason.INVALID_FORMAT);
        }
        if (!nickname.equals(me.getNickname()) && users.existsByNickname(nickname)) {
            return NicknameAvailabilityResponse.unavailable(nickname, Reason.DUPLICATED);
        }
        return NicknameAvailabilityResponse.available(nickname);
    }

    /** 요청한 순서대로 담습니다. 중복된 ID는 한 번만 담습니다. */
    @Transactional(readOnly = true)
    public UserBatchResponse findProfiles(List<String> userIds) {
        if (userIds.size() > MAX_BATCH_SIZE) {
            throw new BusinessException(UserErrorCode.TOO_MANY_IDS);
        }
        Set<String> uniqueIds = new LinkedHashSet<>(userIds);
        // 한 명씩 조회하지 않고 IN 쿼리 한 번으로 가져옵니다.
        Map<String, UserAccount> found = users.findAllById(uniqueIds).stream()
                .collect(Collectors.toMap(UserAccount::getUserId, Function.identity()));

        List<UserBatchResponse.Profile> items = new ArrayList<>();
        List<String> notFoundIds = new ArrayList<>();
        for (String userId : uniqueIds) {
            UserAccount user = found.get(userId);
            if (user == null) {
                notFoundIds.add(userId);
            } else {
                items.add(UserBatchResponse.Profile.from(user));
            }
        }
        return new UserBatchResponse(items, notFoundIds);
    }

    // 탈퇴해도 이미 발급한 access token은 만료될 때까지 Gateway를 통과합니다.
    private static BusinessException unauthorized() {
        return new BusinessException(CommonErrorCode.UNAUTHORIZED);
    }
}
