package com.yorijori.preference.service;

import static com.yorijori.preference.exception.SwipeErrorCode.REASON_NOT_FOUND;
import static com.yorijori.preference.exception.SwipeErrorCode.REASON_UNAVAILABLE;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.common.exception.CommonErrorCode;
import com.yorijori.preference.dto.ReasonQuery;
import com.yorijori.preference.repository.OnboardingRepository;
import com.yorijori.preference.repository.ProfileRepository;
import com.yorijori.preference.repository.RecommendationReasonRepository;
import com.yorijori.preference.repository.RecommendationReasonRepository.Origin;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** PREF-020. 최초 노출 때 동결한 근거만 읽는다. 지금 취향으로 다시 계산하거나 다른 속성으로 바꾸지 않는다. */
@Slf4j
@Service
public class RecommendationReasonService {
    private final OnboardingRepository users;
    private final ProfileRepository profiles;
    private final ProfileService profile;
    private final SwipeService swipe;
    private final RecommendationReasonRepository origins;
    private final JsonMapper json;
    private final TransactionTemplate reads;

    RecommendationReasonService(OnboardingRepository users, ProfileRepository profiles, ProfileService profile,
                                SwipeService swipe, RecommendationReasonRepository origins, JsonMapper json,
                                PlatformTransactionManager transactions) {
        this.users = users;
        this.profiles = profiles;
        this.profile = profile;
        this.swipe = swipe;
        this.origins = origins;
        this.json = json;
        // 카드, 제약, 적용 추천판을 같은 시점으로 읽는다.
        reads = new TransactionTemplate(transactions);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public JsonNode find(String user, String product, ReasonQuery query, String token) {
        try {
            return reads.execute(tx -> read(user, product, query, token));
        } catch (DataAccessException | TransactionException e) {
            // 예외 메시지에는 조회 조건이 들어갈 수 있어 종류만 남긴다.
            log.warn("추천 이유 조회 장애 ({})", e.getClass().getSimpleName());
            throw new BusinessException(REASON_UNAVAILABLE);
        }
    }

    private JsonNode read(String user, String product, ReasonQuery query, String token) {
        if (users.withdrawn(user)) throw new BusinessException(CommonErrorCode.UNAUTHORIZED);
        if (token == null || token.isBlank()) throw missing();
        var origin = origins.origin(user, query.sessionId(), product, token).orElseThrow(this::missing);
        if (!accepted(origin) || !query.snapshotVersion().equals(version(origin.context()))
                || !safe(user, product, origin)) throw missing();
        String message = message(product, origin);
        return json.createObjectNode().put("reasonType", message == null ? "NONE" : "ATTRIBUTE").put("message", message);
    }

    /** 화면을 인계받은 쪽은 토큰을 새로 받는다. 인계 전 표시 주체의 토큰은 인정하지 않는다. */
    private boolean accepted(Origin origin) {
        var ctx = origin.context();
        return origin.writer() != null && !origin.writer().isBlank()
                && origin.writer().equals(ctx.path("writerId").asString(""))
                && ctx.path("assignmentGeneration").asLong(-1) == origin.generation()
                && !ctx.path("countedExposureId").asString("").isBlank()
                && origin.catalog().equals(ctx.at("/firstExposure/catalogVersion").asString(""));
    }

    /** 카드를 만든 판. 내 취향은 노출을 수락할 때 근거와 함께 남기고, 인기순은 배정할 때 남긴 값을 쓴다. */
    private String version(JsonNode ctx) {
        var frozen = ctx.at("/firstExposure/snapshotVersion");
        return (frozen.isMissingNode() && ctx.at("/firstExposure/selection").isMissingNode()
                ? ctx.path("snapshotVersion") : frozen).asString(null);
    }

    private boolean safe(String user, String product, Origin origin) {
        if (origin.item() == null) return false;
        var member = profiles.find(user).orElse(null);
        return member != null && swipe.eligible(product, origin.dictionary(), origin.item(),
                profile.safety(member, profiles.constraints(user, member.epoch())));
    }

    private String message(String product, Origin origin) {
        var ctx = origin.context();
        var evidence = ctx.path("firstExposure");
        var selection = evidence.path("selection");
        if (selection.isMissingNode()) {
            // 내 취향 순번으로 공급한 카드인데 선정 근거가 없으면 이유 없음으로 단정하지 않는다.
            if (Set.of("PERSONAL", "EXPLORE").contains(ctx.path("actualType").asString(""))) throw missing();
            return null;
        }
        if (!HomeNavigation.consistent(ctx, evidence, selection, product, origin.catalog())) throw missing();
        return selection.path("message").asString(null);
    }

    private BusinessException missing() {
        return new BusinessException(REASON_NOT_FOUND);
    }
}
