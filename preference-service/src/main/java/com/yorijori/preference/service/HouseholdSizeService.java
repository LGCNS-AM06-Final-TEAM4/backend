package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.HouseholdSize.Applied;
import com.yorijori.preference.dto.HouseholdSize.Command;
import com.yorijori.preference.exception.HouseholdSizeErrorCode;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.repository.HouseholdSizeRepository;
import com.yorijori.preference.repository.OnboardingRepository;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** PREF-I02. 온보딩 가구 범주와 따로, 다음 조합에 쓸 기본 인원을 저장하거나 지운다. */
@Service
@RequiredArgsConstructor
public class HouseholdSizeService {
    // PREF-I01(CombinationContextService)의 환산과 같아야 한다.
    private static final Map<String, Integer> BANDS = Map.of("ONE", 1, "TWO", 2, "THREE_FOUR", 3, "FIVE_PLUS", 5);
    private static final int MAX = 20;

    private final OnboardingService transactions;
    private final OnboardingRepository users;
    private final HouseholdSizeRepository sizes;

    public Applied change(String user, UUID key, long version, Command command) {
        Integer next = command.headcount();
        if (next != null && (next < 1 || next > MAX)) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        String hash = OnboardingService.requestHash(
                List.of("PREF-I02", version, next == null ? "ONBOARDING_DEFAULT" : next));
        return transactions.write(() -> {
            // lockUser는 없는 사용자의 행을 만든다. 내부 호출이 모르는 계정을 만들지 않게 먼저 확인한다.
            if (!sizes.known(user)) throw new BusinessException(OnboardingErrorCode.USER_NOT_FOUND);
            long epoch = users.lockUser(user);
            if (users.withdrawn(user)) throw new BusinessException(OnboardingErrorCode.USER_NOT_FOUND);
            // 응답을 못 받은 재전송은 그 뒤 프로필 판이 바뀌었어도 원래 결과를 확인할 수 있어야 한다.
            var receipt = sizes.receipt(user, key);
            if (receipt.isPresent()) {
                if (!hash.equals(receipt.get().hash()) || receipt.get().applied() == null) {
                    throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
                }
                return receipt.get().applied();
            }
            var saved = sizes.find(user).filter(s -> s.band() != null && BANDS.containsKey(s.band()))
                    .orElseThrow(() -> new BusinessException(HouseholdSizeErrorCode.ONBOARDING_INCOMPLETE));
            if (saved.version() != version) throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
            // 값이 그대로면 판을 올리지 않아 열려 있는 다른 편집을 충돌시키지 않는다.
            boolean changed = !Objects.equals(saved.size(), next);
            if (changed) sizes.update(user, next);
            var applied = new Applied(next == null ? BANDS.get(saved.band()) : next, changed ? version + 1 : version);
            sizes.saveReceipt(user, key, hash, epoch, applied);
            return applied;
        });
    }
}
