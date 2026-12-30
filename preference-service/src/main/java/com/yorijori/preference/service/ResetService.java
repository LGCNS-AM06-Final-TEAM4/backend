package com.yorijori.preference.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.ResetRequest;
import com.yorijori.preference.dto.ResetResponse;
import com.yorijori.preference.exception.OnboardingErrorCode;
import com.yorijori.preference.exception.ResetErrorCode;
import com.yorijori.preference.exception.SwipeErrorCode;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.ResetRepository;
import com.yorijori.preference.repository.SwipeRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ResetService {
    private final OnboardingService transactions;
    private final OnboardingRepository users;
    private final SwipeRepository commands;
    private final ResetRepository resets;
    private final ProfileRepository profiles;
    private final ProfileService profileService;

    public ResetResponse reset(String user, ResetRequest request) {
        String hash = OnboardingService.requestHash(List.of("PREF-006", user, request));
        try {
            return transactions.write(() -> apply(user, request, hash));
        } catch (BusinessException e) {
            // PREF-006의 롤백 확정 응답은 503이다. 결과 불명은 공통 재시도 응답을 유지한다.
            if (e.getErrorCode() == OnboardingErrorCode.SAVE_FAILED) {
                throw new BusinessException(ResetErrorCode.SAVE_FAILED);
            }
            throw e;
        }
    }

    private ResetResponse apply(String user, ResetRequest request, String hash) {
        String key = request.commandId();
        if (!commands.claim(user, key)) throw new BusinessException(CommonErrorCode.COMMAND_IN_PROGRESS);
        long epoch = users.lockUser(user);
        if (users.withdrawn(user)) throw new BusinessException(ResetErrorCode.ACCOUNT_BLOCKED);
        var previous = commands.receipt(user, key);
        if (previous.isPresent()) {
            var saved = previous.get();
            if (!hash.equals(saved.hash())) throw new BusinessException(CommonErrorCode.COMMAND_PAYLOAD_MISMATCH);
            return ResetResponse.completed(saved.epoch());
        }
        if (epoch != Long.parseLong(request.expectedEpoch())) throw new BusinessException(SwipeErrorCode.STALE_EPOCH);
        if (epoch == Long.MAX_VALUE || !resets.consistent(user)) throw new BusinessException(ResetErrorCode.SAVE_FAILED);

        var profile = profiles.find(user).orElseThrow(() -> new BusinessException(ResetErrorCode.ACCOUNT_BLOCKED));
        var constraints = profiles.constraints(user, epoch);
        var before = profileService.safety(profile, constraints);
        var after = profileService.safety(profile, constraints.stream().filter(row -> "DIRECT".equals(row.source())).toList());
        boolean safetyChanged = !before.equals(after);

        resets.invalidateGuides(user);
        resets.clearBehavior(user, epoch, after.retainedIngredients());
        if (!resets.cleared(user)) throw new BusinessException(ResetErrorCode.SAVE_FAILED);
        resets.advance(user, safetyChanged);
        if (safetyChanged) profiles.publishSafety(user, after.codes(), after.retainedIngredients());
        resets.complete(user, key, hash);
        return ResetResponse.completed(epoch + 1);
    }
}
