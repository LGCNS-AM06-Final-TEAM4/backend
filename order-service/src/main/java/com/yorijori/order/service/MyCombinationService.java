package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.Ids;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.MyCombinationDto;
import com.yorijori.order.repository.PurchasedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 내 조합 (팀 API 명세서 v1.0부터 order-service 담당).
 * saved_combination: is_saved = true → 저장한 조합(SAVED 탭), false → 임시 저장(DRAFT 탭).
 */
@Service
public class MyCombinationService {

    private static final ZoneOffset KST = ZoneOffset.ofHours(9);
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 50;
    /** 임시 저장 보관 기간 (FN-CMB-049, 팀 명세 ORD-023 비고). 기산점은 임시 저장이 시작된 시각(saved_at), 수정해도 안 바뀜. */
    public static final int DRAFT_KEEP_DAYS = 7;

    private static final String SAVED = "SAVED";
    private static final String PURCHASED = "PURCHASED";

    private final SavedCombinationRepository saved;
    private final PurchasedCombinationRepository purchased;
    private final ProductLookup products;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public MyCombinationService(SavedCombinationRepository saved, PurchasedCombinationRepository purchased,
                                ProductLookup products, TransactionTemplate tx, ObjectMapper json) {
        this.saved = saved;
        this.purchased = purchased;
        this.products = products;
        this.tx = tx;
        this.json = json;
    }

    /**
     * API-ORD-023 나만의 조합 목록 조회
     * ① tab·size·cursor 확인 ② 탭 전체 개수 + 이번 페이지(size+1개 읽어 다음 페이지 판단)
     * ③ 페이지 조합들의 구성 줄을 한 번에 읽고 상품 정보도 한 번에 받아 금액 계산 (품절 제외)
     * ④ SAVED면 결제한 적 있는지(purchased), DRAFT면 남은 기간(expiresAt)
     */
    public MyCombinationDto.ListResponse list(String userId, String tab, String cursor, Integer size) {
        String t = tab == null || tab.isBlank() ? "SAVED" : tab.trim();
        if (!t.equals("SAVED") && !t.equals("DRAFT")) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "tab: SAVED, DRAFT 중 하나여야 해요.");
        }
        boolean isSaved = t.equals("SAVED");
        int limit = size == null ? DEFAULT_SIZE : size;
        if (limit < 1 || limit > MAX_SIZE) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "size: 1~" + MAX_SIZE + " 사이여야 해요.");
        }
        OffsetDateTime afterAt = null;
        String afterId = null;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8)
                        .split("\\|", 2);
                afterAt = OffsetDateTime.parse(parts[0]);
                afterId = parts[1];
            } catch (RuntimeException e) {
                throw new BusinessException(OrderErrorCode.VALIDATION_ERROR,
                        "cursor: 올바르지 않은 값이에요. 이전 응답의 nextCursor를 그대로 보내 주세요.");
            }
        }
        OffsetDateTime draftSince = OffsetDateTime.now(KST).minusDays(DRAFT_KEEP_DAYS);

        int total = saved.countTab(userId, isSaved, draftSince);
        List<SavedCombinationRepository.ListRow> rows =
                saved.findTab(userId, isSaved, draftSince, afterAt, afterId, limit + 1);
        boolean hasNext = rows.size() > limit;
        List<SavedCombinationRepository.ListRow> page = hasNext ? rows.subList(0, limit) : rows;
        List<String> ids = page.stream().map(SavedCombinationRepository.ListRow::savedCombinationId).toList();

        // 금액: 지금 판매가(할인가 우선) × 수량, 품절 제외. 상품 서비스 장애면 snapshot → 저장 당시 값
        List<SavedCombinationRepository.ItemRow> items = saved.findItemsOf(ids);
        Set<String> productIds = new LinkedHashSet<>();
        Map<String, String> payloads = new HashMap<>();
        items.forEach(i -> {
            productIds.add(i.productId());
            if (i.payload() != null) payloads.putIfAbsent(i.productId(), i.payload());
        });
        ProductLookup.Result shown = products.lookup(productIds, payloads);
        Map<String, int[]> lineCount = new LinkedHashMap<>(); // id → {구성 줄 수}
        Map<String, Long> amount = new HashMap<>();
        for (SavedCombinationRepository.ItemRow i : items) {
            lineCount.computeIfAbsent(i.savedCombinationId(), k -> new int[1])[0]++;
            ProductLookup.Shown p = shown.get(i.productId());
            if (!p.soldOut()) {
                amount.merge(i.savedCombinationId(), p.amount(i.quantity()), Long::sum);
            }
        }
        Set<String> bought = isSaved ? new HashSet<>(saved.findPurchased(userId, ids)) : Set.of();
        // 결제한 피드·다시 담기 조합으로 만든 임시 저장은 출처가 구매 조합 ID라 S-08에서 열 AI 조합이 없다
        Set<String> fromPurchase = isSaved ? Set.of() : purchased.findExistingIds(userId, page.stream()
                .map(SavedCombinationRepository.ListRow::sourceCombinationId).filter(Objects::nonNull).toList());

        List<Object> out = new ArrayList<>();
        for (SavedCombinationRepository.ListRow r : page) {
            String id = r.savedCombinationId();
            int itemCount = lineCount.getOrDefault(id, new int[1])[0];
            long totalAmount = amount.getOrDefault(id, 0L);
            if (isSaved) {
                out.add(new MyCombinationDto.SavedItem(id, r.title(), r.imageUrl(), itemCount, totalAmount,
                        format(r.savedAt()), bought.contains(id)));
            } else {
                String combinationId = fromPurchase.contains(r.sourceCombinationId()) ? null : r.sourceCombinationId();
                out.add(new MyCombinationDto.DraftItem(id, combinationId, r.title(), r.imageUrl(),
                        itemCount, totalAmount, format(r.updatedAt()), format(r.savedAt().plusDays(DRAFT_KEEP_DAYS))));
            }
        }
        String nextCursor = null;
        if (hasNext) {
            SavedCombinationRepository.ListRow last = page.get(page.size() - 1);
            nextCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (last.at().toString() + "|" + last.savedCombinationId()).getBytes(StandardCharsets.UTF_8));
        }
        return new MyCombinationDto.ListResponse(total, out, nextCursor, hasNext);
    }

    // ------------------------------------------------------------------ API-ORD-025

    /** 상세 화면에 보여 줄 구성 줄 1개 (지금 가격을 붙이기 전). payload = 상품 정보를 못 받을 때 대신 값. */
    private record SourceLine(String productId, int quantity, String payload) {}

    /**
     * API-ORD-025 저장·구매 조합 상세 조회
     * ① type 확인 → 행 찾기 (없거나 type과 ID 종류가 안 맞으면 404, 남의 것이면 403)
     * ② 구성: SAVED는 saved_combination_item, PURCHASED는 그 주문 그룹의 order_line (품절로 빠진 상품은 처음부터 없음)
     * ③ 가격은 지금 값 (상품 서비스 → 장애면 product_snapshot → 저장·결제 당시 값). 합계는 품절 제외
     * ④ saved: SAVED는 is_saved, PURCHASED는 이어진 저장 조합이 저장 상태인지 [가정]
     * ⑤ shared·feedId: 구매 조합의 shared_post_id (ORD-I04가 기록). 저장 조합은 공유 대상이 아니라 false·null
     */
    public MyCombinationDto.DetailResponse detail(String userId, String myCombinationId, String type) {
        String t = checkType(type);
        String title;
        String imageUrl;
        String status;
        boolean isSaved;
        String purchasedAt = null;
        String feedId = null;
        List<SourceLine> lines = new ArrayList<>();
        if (t.equals(SAVED)) {
            SavedCombinationRepository.SavedRow s = ownedSaved(userId, myCombinationId);
            title = s.title();
            imageUrl = s.imageUrl();
            isSaved = s.saved();
            status = s.saved() ? "SAVED" : "DRAFT";
            saved.findItemsOf(List.of(s.savedCombinationId()))
                    .forEach(i -> lines.add(new SourceLine(i.productId(), i.quantity(), i.payload())));
        } else {
            PurchasedCombinationRepository.PurchasedRow p = ownedPurchased(userId, myCombinationId);
            title = p.title();
            imageUrl = p.imageUrl();
            status = PURCHASED;
            purchasedAt = format(p.purchasedAt());
            feedId = p.sharedPostId();
            isSaved = linkedSaved(userId, p).map(SavedCombinationRepository.SavedRow::saved).orElse(false);
            for (PurchasedCombinationRepository.LineRow l : purchased.findLines(p.orderGroupId())) {
                lines.add(new SourceLine(l.productId(), l.quantity(), payloadOf(l)));
            }
        }

        Set<String> productIds = new LinkedHashSet<>();
        Map<String, String> payloads = new HashMap<>();
        lines.forEach(l -> {
            productIds.add(l.productId());
            if (l.payload() != null) payloads.putIfAbsent(l.productId(), l.payload());
        });
        ProductLookup.Result shown = products.lookup(productIds, payloads);
        List<MyCombinationDto.DetailItem> items = new ArrayList<>();
        long total = 0;
        int soldOut = 0;
        for (SourceLine l : lines) {
            ProductLookup.Shown p = shown.get(l.productId());
            long amount = p.amount(l.quantity());
            items.add(new MyCombinationDto.DetailItem(l.productId(), p.name(), p.imageUrl(), p.price(),
                    p.discountPrice(), l.quantity(), amount, p.soldOut()));
            if (p.soldOut()) {
                soldOut++;
            } else {
                total += amount;
            }
        }
        return new MyCombinationDto.DetailResponse(myCombinationId, t, title, imageUrl, status, isSaved, purchasedAt,
                feedId != null, feedId, items.size(), total, soldOut, items);
    }

    // ------------------------------------------------------------------ API-ORD-024

    /**
     * API-ORD-024 나만의 조합 선택 해제 (저장한 조합 탭 편집 모드)
     * ① 비었으면 400 EMPTY_SELECTION
     * ② 행 잠금 → 없는 ID가 있으면 404, 남의 것이 있으면 403 (하나라도 있으면 아무것도 안 바꿈) [가정]
     * ③ is_saved = false (이미 해제된 것은 그대로, unsavedCount에서 뺌). 구매 기록은 건드리지 않는다
     */
    public MyCombinationDto.BatchUnsaveResponse batchUnsave(String userId, MyCombinationDto.BatchUnsaveRequest request) {
        List<String> ids = request == null || request.savedCombinationIds() == null ? List.of()
                : request.savedCombinationIds().stream()
                        .filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if (ids.isEmpty()) {
            throw new BusinessException(OrderErrorCode.EMPTY_SELECTION, "저장 해제할 조합을 선택해 주세요.");
        }
        return tx.execute(status -> {
            saved.lockUser(userId); // EVT-005 처리와 겹치지 않게
            List<SavedCombinationRepository.SavedRow> rows = saved.lockMany(ids);
            if (rows.size() != ids.size()) {
                throw new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND);
            }
            if (rows.stream().anyMatch(r -> !r.userId().equals(userId))) {
                throw new BusinessException(OrderErrorCode.FORBIDDEN);
            }
            int changed = saved.setSaved(ids, false);
            int remaining = saved.countTab(userId, true, OffsetDateTime.now(KST));
            return new MyCombinationDto.BatchUnsaveResponse(changed, remaining);
        });
    }

    // ------------------------------------------------------------------ API-ORD-021

    /**
     * API-ORD-021 내 조합 저장 상태 반영 (C-01 헤더 버튼). 같은 요청을 다시 보내도 결과가 같다.
     * - type=SAVED: 그 저장 조합의 is_saved를 바꾼다
     * - type=PURCHASED: 구매 조합에는 저장 표시 컬럼이 없어, 이어진 저장 조합으로 표시한다 [가정]
     *   이어진 저장 조합 = 이 결제가 저장 조합을 결제한 것이면 그 조합, AI 조합이면 같은 AI 조합의 저장 조합,
     *   그 밖(피드·다시 담기)은 이 구매 조합으로 만든 저장 조합.
     *   saved=true인데 없으면 결제한 구성(order_line)으로 새로 만든다. saved=false인데 없으면 바꿀 것이 없다
     * 하나의 상황에는 조합 하나만 저장 (팀 명세): 저장하면 같은 situation_key로 저장돼 있던 다른 조합은 저장 해제(임시 저장 탭) [가정]
     */
    public MyCombinationDto.SavedResponse setSaved(String userId, String myCombinationId, String type, boolean save) {
        String t = checkType(type);
        return tx.execute(status -> {
            saved.lockUser(userId); // EVT-005 처리와 겹치지 않게
            if (t.equals(SAVED)) {
                SavedCombinationRepository.SavedRow s = saved.lockMany(List.of(myCombinationId)).stream().findFirst()
                        .orElseThrow(() -> new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND));
                if (!s.userId().equals(userId)) {
                    throw new BusinessException(OrderErrorCode.FORBIDDEN);
                }
                saved.setSaved(List.of(myCombinationId), save);
                if (save) {
                    saved.unsaveOthersInSituation(userId, myCombinationId);
                }
                return new MyCombinationDto.SavedResponse(myCombinationId, SAVED, myCombinationId, save,
                        save ? "SAVED" : "DRAFT");
            }
            PurchasedCombinationRepository.PurchasedRow p = ownedPurchased(userId, myCombinationId);
            Optional<SavedCombinationRepository.SavedRow> linked = linkedSaved(userId, p);
            String savedId;
            if (linked.isPresent()) {
                savedId = linked.get().savedCombinationId();
                saved.lockMany(List.of(savedId));
                saved.setSaved(List.of(savedId), save);
            } else if (save) {
                savedId = createFromPurchase(userId, p);
            } else {
                savedId = null;
            }
            if (save) {
                saved.unsaveOthersInSituation(userId, savedId);
            }
            return new MyCombinationDto.SavedResponse(myCombinationId, PURCHASED, savedId, save, PURCHASED);
        });
    }

    /** 결제한 구성으로 저장 조합을 새로 만든다. NOT NULL 컬럼 중 구매 기록에 없는 값은 [가정] 기본값. */
    private String createFromPurchase(String userId, PurchasedCombinationRepository.PurchasedRow p) {
        String id = Ids.newId();
        // AI 조합이면 그 AI 조합 ID를 출처로 → 나중에 EVT-005가 같은 행을 갱신한다
        String source = "AI_COMBINATION".equals(p.groupKind()) && p.groupSource() != null
                ? p.groupSource() : p.purchaseCombinationId();
        saved.insertHead(id, userId, source, p.situationCode() != null ? p.situationCode() : "GENERAL", p.title(),
                "COOK", p.servings() != null ? p.servings() : 1, p.imageUrl(), true);
        for (PurchasedCombinationRepository.LineRow l : purchased.findLines(p.orderGroupId())) {
            saved.insertItem(Ids.newId(), id, l.productId(), l.skuId(), l.role() != null ? l.role() : "MAIN",
                    l.quantity(), payloadOf(l));
        }
        return id;
    }

    // ------------------------------------------------------------------ 도우미

    private static String checkType(String type) {
        if (type == null || !(type.trim().equals(SAVED) || type.trim().equals(PURCHASED))) {
            throw new BusinessException(OrderErrorCode.VALIDATION_ERROR, "type: SAVED, PURCHASED 중 하나여야 해요.");
        }
        return type.trim();
    }

    private SavedCombinationRepository.SavedRow ownedSaved(String userId, String id) {
        SavedCombinationRepository.SavedRow s = saved.find(id)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND));
        if (!s.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        return s;
    }

    private PurchasedCombinationRepository.PurchasedRow ownedPurchased(String userId, String id) {
        PurchasedCombinationRepository.PurchasedRow p = purchased.find(id)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.MY_COMBINATION_NOT_FOUND));
        if (!p.userId().equals(userId)) {
            throw new BusinessException(OrderErrorCode.FORBIDDEN);
        }
        return p;
    }

    /** 구매 조합과 이어진 내 저장 조합 [가정]. 021 설명 참고. */
    private Optional<SavedCombinationRepository.SavedRow> linkedSaved(String userId,
                                                                      PurchasedCombinationRepository.PurchasedRow p) {
        if ("SAVED_COMBINATION".equals(p.groupKind()) && p.groupSource() != null) {
            Optional<SavedCombinationRepository.SavedRow> s = saved.find(p.groupSource())
                    .filter(r -> r.userId().equals(userId));
            if (s.isPresent()) return s;
        }
        if ("AI_COMBINATION".equals(p.groupKind()) && p.groupSource() != null) {
            Optional<SavedCombinationRepository.SavedRow> s = saved.findBySource(userId, p.groupSource());
            if (s.isPresent()) return s;
        }
        return saved.findBySource(userId, p.purchaseCombinationId());
    }

    /** 결제 줄의 당시 값 → 상품 정보 대신 값(ProductLookup payload 모양). */
    private String payloadOf(PurchasedCombinationRepository.LineRow l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", l.name());
        m.put("imageUrl", l.imageUrl());
        m.put("price", l.unitPrice() == null ? null : l.unitPrice().setScale(0, RoundingMode.HALF_UP).longValue());
        m.put("discountPrice", null);
        m.put("soldOut", false);
        m.put("skuId", l.skuId());
        return json.writeValueAsString(m);
    }

    private static String format(OffsetDateTime t) {
        return t == null ? null : t.atZoneSameInstant(KST).toOffsetDateTime().truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}
