package com.yorijori.identity.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.identity.domain.UserAccount;
import com.yorijori.identity.dto.UserBatchResponse;
import com.yorijori.identity.exception.UserErrorCode;
import com.yorijori.identity.repository.UserAccountRepository;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UserProfileService {

    private static final int MAX_BATCH_SIZE = 100;

    private final UserAccountRepository users;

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
}
