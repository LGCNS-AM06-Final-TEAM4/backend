package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.ImageFallback;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.InternalDto;
import com.yorijori.order.repository.CartRepository;
import com.yorijori.order.repository.InternalRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import com.yorijori.order.domain.Times;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 내부 API (팀 API 명세서 v1.0): 다른 서비스가 userId를 경로로 넘겨 부른다 (X-User-Id 헤더 안 씀, Gateway 비노출).
 * I01 preference / I02 community / I03·I05 combination. I04(공유 상태 반영)는 community가 게시한 뒤 부른다.
 *
 * 탈퇴한 사용자(EVT-001, withdrawal_state): 데이터는 지우지 않고 사용자 단위로 삭제 상태다. 공통 규격 "삭제 상태인
 * 데이터는 조회 결과에 넣지 않는다"에 따라 내부 조회도 데이터가 없는 것처럼 답한다.
 * I01 → 0, 0 / I02 → 빈 목록 / I03 → 모두 산 적 없음 / I04·I05 → 404 MY_COMBINATION_NOT_FOUND
 */
@Service
public class InternalService {
    static final int MAX_CHECK_IDS = 100;

    private final InternalRepository repository;
    private final CartRepository cart;
    private final SavedCombinationRepository saved;
    private final WithdrawalRepository withdrawal;

    public InternalService(InternalRepository repository, CartRepository cart, SavedCombinationRepository saved,
                           WithdrawalRepository withdrawal) {
        this.repository = repository;
        this.cart = cart;
        this.saved = saved;
        this.withdrawal = withdrawal;
    }

    /**
     * API-ORD-I01 장바구니 담은 수·현재 수. 장바구니가 없는 사용자도 0, 0 (오류 아님).
     * since는 ISO-8601 (예: 2026-12-17T15:00:00Z). 쿼리에서 '+'가 공백으로 바뀌어 오면 되돌린다.
     */
    public InternalDto.CartAdditionCount cartAdditions(String userId, String since) {
        if (since == null || since.isBlank()) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "since: 필수 값이에요. (ISO-8601, 예: 2026-12-17T15:00:00Z)");
        }
        OffsetDateTime from = parseTime("since", since.replace(' ', '+'));
        if (withdrawal.isWithdrawn(userId)) {
            return new InternalDto.CartAdditionCount(0, 0);
        }
        String cartId = Ids.cartId(userId);
        return new InternalDto.CartAdditionCount(repository.countAddedSince(cartId, from), cart.countEntries(cartId));
    }

    /**
     * API-ORD-I02 구매 조합 구성. community가 게시할 조합을 고를 때·게시할 때 부른다.
     * - purchaseCombinationIds가 있으면 그것만 (남의 것·없는 것은 빠짐)
     * - shared: false → 아직 공유하지 않은 것만, true → 공유한 것만, 생략 → 전부 (I04가 기록한 shared_post_id 기준)
     * - 없거나 탈퇴한 사용자는 빈 목록 (회원 테이블이 없어 구분할 수 없음, community 합의로 404 USER_NOT_FOUND 없음)
     */
    public InternalDto.PurchasedCombinations purchasedCombinations(String userId, List<String> ids, Boolean shared) {
        List<String> wanted = ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if ((ids != null && !ids.isEmpty() && wanted.isEmpty()) || withdrawal.isWithdrawn(userId)) {
            return new InternalDto.PurchasedCombinations(List.of());
        }
        List<InternalRepository.PcRow> rows = repository.findPurchased(userId, wanted, shared);
        Map<String, List<InternalRepository.LineRow>> linesByGroup = new HashMap<>();
        repository.findLines(rows.stream().map(InternalRepository.PcRow::orderGroupId).toList())
                .forEach(l -> linesByGroup.computeIfAbsent(l.orderGroupId(), k -> new ArrayList<>()).add(l));
        List<InternalDto.PurchasedCombination> out = new ArrayList<>();
        for (InternalRepository.PcRow r : rows) {
            List<InternalRepository.LineRow> lines = linesByGroup.getOrDefault(r.orderGroupId(), List.of());
            long paid = lines.stream().mapToLong(l -> won(l.lineTotal())).sum();
            out.add(new InternalDto.PurchasedCombination(r.purchaseCombinationId(), r.orderId(), format(r.purchasedAt()),
                    r.title(), r.imageUrl(),
                    ImageFallback.firstUsable(lines.stream().map(InternalRepository.LineRow::imageUrl).toList()),
                    r.servings(), r.situationCode(), paid,
                    lines.stream().map(l -> new InternalDto.PurchasedLine(l.productId(), l.skuId(), l.quantity(),
                            l.role(), l.productName(), won(l.unitPrice()))).toList()));
        }
        return new InternalDto.PurchasedCombinations(out);
    }

    /** API-ORD-I03 상품 구매 이력 확인. 요청한 순서대로 (중복 ID는 한 번). 빈 목록이면 빈 응답. */
    public InternalDto.PurchasedProducts purchasedProducts(String userId, InternalDto.PurchasedProductsRequest request) {
        List<String> ids = request == null || request.productIds() == null ? List.of()
                : request.productIds().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        if (ids.size() > MAX_CHECK_IDS) {
            throw new BusinessException(OrderErrorCode.TOO_MANY_IDS, "productIds: 한 번에 " + MAX_CHECK_IDS + "개까지 확인할 수 있어요. (보낸 개수 " + ids.size() + ")");
        }
        Map<String, OffsetDateTime> last = new LinkedHashMap<>();
        if (!withdrawal.isWithdrawn(userId)) {
            repository.findLastPurchases(userId, ids).forEach(p -> last.put(p.productId(), p.lastPaidAt()));
        }
        return new InternalDto.PurchasedProducts(ids.stream()
                .map(id -> new InternalDto.PurchasedProduct(id, last.containsKey(id), format(last.get(id))))
                .toList());
    }

    /**
     * API-ORD-I04 내 조합 공유 상태 반영.
     * ① 구매 조합 찾기 — 저장 조합 ID이거나 PAID가 아니면 409 NOT_PURCHASED, 아예 없거나 탈퇴한 사용자면 404
     * ② 본문 userId가 주인이 아니면 403
     * ③ 공유 표시. 같은 요청을 다시 보내도 결과가 같다. 이미 공유된 조합은 바꾸지 않고 먼저 저장된 feedId를 준다 (community 합의)
     */
    @Transactional
    public InternalDto.ShareResponse share(String purchaseCombinationId, InternalDto.ShareRequest request) {
        OffsetDateTime sharedAt = parseTime("sharedAt", request.sharedAt());
        String userId = request.userId().trim();
        String feedId = request.feedId().trim();
        InternalRepository.ShareTarget target = repository.findShareTarget(purchaseCombinationId).orElse(null);
        if (target == null) {
            String owner = saved.find(purchaseCombinationId).map(SavedCombinationRepository.SavedRow::userId)
                    .orElseThrow(() -> new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND));
            throw new BusinessException(owner.equals(userId) ? OrderErrorCode.NOT_PURCHASED : OrderErrorCode.FORBIDDEN);
        }
        if (!target.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        if (withdrawal.isWithdrawn(userId)) {
            throw new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND); // 탈퇴로 삭제 상태인 조합
        }
        if (!"PAID".equals(target.orderStatus())) {
            throw new BusinessException(OrderErrorCode.NOT_PURCHASED);
        }
        repository.markShared(purchaseCombinationId, feedId, sharedAt);
        return new InternalDto.ShareResponse(purchaseCombinationId, true,
                repository.findSharedPostId(purchaseCombinationId).orElse(feedId));
    }

    /**
     * API-ORD-I05 AI 조합의 내 조합 상태. 없으면(또는 7일 지난 임시 저장) 404 MY_COMBINATION_NOT_FOUND.
     * 사용자가 지운 조합은 saved=false, status=DELETED로 준다. savedStateAt = 저장 여부를 마지막으로 반영한 시각 (#258).
     */
    public InternalDto.MyCombinationState myCombinationState(String userId, String combinationId) {
        if (withdrawal.isWithdrawn(userId)) {
            throw new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND);
        }
        OffsetDateTime draftSince = Times.now().minusDays(MyCombinationService.DRAFT_KEEP_DAYS);
        InternalRepository.SavedState s = repository.findByCombination(userId, combinationId, draftSince)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND));
        boolean saved = s.saved() && !s.deleted();
        String status = s.deleted() ? "DELETED" : saved ? "SAVED" : "DRAFT";
        return new InternalDto.MyCombinationState(s.savedCombinationId(), saved, status, s.sourceVersion(),
                s.savedStateAt() == null ? null : format(s.savedStateAt()));
    }

    private static OffsetDateTime parseTime(String field, String value) {
        try {
            return OffsetDateTime.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, field + ": ISO-8601 시각이어야 해요. (예: 2026-12-17T15:00:00Z)");
        }
    }

    private static long won(BigDecimal v) {
        return v == null ? 0 : v.setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static String format(OffsetDateTime t) {
        return Times.iso(t);
    }
}
