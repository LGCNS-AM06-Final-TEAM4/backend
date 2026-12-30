package com.yorijori.order.service;

import com.yorijori.order.domain.Ids;
import com.yorijori.order.dto.CombinationSavedEvent;
import com.yorijori.order.repository.InboxRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import com.yorijori.order.repository.WithdrawalRepository;
import com.yorijori.order.domain.Times;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * EVT-005 처리: AI 조합을 나만의 조합(saved_combination)에 반영한다.
 * 이벤트 1건 = 트랜잭션 1개. inbox 기록과 저장이 함께 성공하거나 함께 취소된다.
 */
@Service
public class CombinationSavedHandler {

    private static final Logger log = LoggerFactory.getLogger(CombinationSavedHandler.class);

    static final String CONSUMER = "order-service.EVT-005";

    private final SavedCombinationRepository saved;
    private final InboxRepository inbox;
    private final WithdrawalRepository withdrawal;
    private final TransactionTemplate tx;

    public CombinationSavedHandler(SavedCombinationRepository saved, InboxRepository inbox,
                                   WithdrawalRepository withdrawal, TransactionTemplate tx) {
        this.saved = saved;
        this.inbox = inbox;
        this.withdrawal = withdrawal;
        this.tx = tx;
    }

    /**
     * ① 사용자 잠금 → ② 이미 처리한 eventId면 끝, 탈퇴한 사용자면 처리 완료로 기록만 하고 끝
     * ③ 구성: 행이 없으면 만들고, 받은 version이 더 크면 바꾼다. 작거나 같으면 구성만 무시 (팀 명세 EVT-005)
     *    저장한 조합도 구성은 바로 바뀐다 [가정: 저장본 동기화 미정]
     * ④ 저장 여부: version과 관계없이 반영한다 (명세 "SAVE·UNSAVE의 저장 여부는 반영").
     *    편집(DRAFT)이 저장(SAVE)보다 늦게 와도 저장이 빠지지 않는다.
     *    SAVE → 저장, UNSAVE → 삭제(임시 저장으로 돌리지 않음), DRAFT → 그대로
     *    단 저장 여부를 마지막으로 반영한 시각(saved_state_at)보다 오래된 SAVE·UNSAVE는 무시한다 (#258, occurredAt 기준).
     *    ORD-021·024의 삭제·저장도 이 시각을 남겨, 삭제 뒤 늦게 온 예전 SAVE가 조합을 되살리지 않는다
     *    같은 상황의 다른 조합은 건드리지 않는다 (12/24 팀 결정 C안). 같은 조합은 combinationId로 한 행만 둔다
     * ⑤ 임시 저장 개수 제한은 없다 (팀 결정, 명세 EVT-005의 5개 문장은 combination 담당이 고칠 예정).
     *    7일 지난 것은 1시간마다 removeExpiredDrafts가 삭제 상태로 바꾼다 (행은 지우지 않음, 팀 명세 ORD-023)
     *    삭제 상태인 임시 저장에 DRAFT가 와도 숨은 채로 구성만 갱신, SAVE가 오면 되살려 저장
     *    결제한 AI 조합은 임시 저장 탭에 두지 않는다: 결제 때 CheckoutService가 삭제 상태로 바꾸고,
     *    결제보다 늦게 온 첫 DRAFT는 삭제 상태로 만든다 (저장한 조합은 그대로)
     */
    public void handle(CombinationSavedEvent e) {
        e.validate();
        String result = tx.execute(status -> {
            saved.lockUser(e.userId());
            if (!inbox.markProcessed(CONSUMER, e.eventId(), "combination-service", e.combinationId(), e.version())) {
                return "이미 처리한 이벤트 → 무시";
            }
            if (withdrawal.isWithdrawn(e.userId())) {
                return "탈퇴한 사용자 → 반영하지 않음"; // 탈퇴 뒤 늦게 온 이벤트로 데이터가 생기지 않게 한다
            }
            return apply(e);
        });
        log.info("EVT-005 {} user={} combination={} v{}: {}", e.action(), e.userId(), e.combinationId(), e.version(),
                result);
    }

    private String apply(CombinationSavedEvent e) {
        boolean save = e.action().equals("SAVE");
        Optional<SavedCombinationRepository.SavedRow> found = saved.findBySourceIncludingDeleted(e.userId(), e.combinationId());
        String id;
        String what;
        if (found.isEmpty()) {
            if (e.action().equals("UNSAVE")) {
                return "나만의 조합에 없음 → 바꿀 것 없음";
            }
            // 지워진(7일 만료) 임시 저장이 늦게 온 옛 이벤트로 되살아나지 않게 한다
            if (!save && e.version() <= inbox.maxRevision(CONSUMER, e.combinationId(), e.eventId())) {
                return "이미 지나간 version → 무시";
            }
            OffsetDateTime now = Times.now();
            // 임시 저장 7일은 조합이 만들어진 시각부터. 늦게 받아도 기간이 늘지 않는다
            OffsetDateTime startedAt = save || e.occurredTime().isAfter(now) ? now : e.occurredTime();
            id = Ids.newId();
            saved.insertFromEvent(id, e.userId(), e.combinationId(), e.situationKey(), e.title(), e.mode(),
                    e.servings(), e.imageUrl(), e.version(), save, startedAt);
            insertItems(id, e.items());
            if (save) {
                saved.recordSavedState(List.of(id), stateTime(e));
                what = "새로 만듦 " + id;
            } else if (saved.isPurchasedAiCombination(e.userId(), e.combinationId())) {
                // 결제가 이 DRAFT보다 먼저 끝났으면 임시 저장 탭에 보이지 않게 삭제 상태로 만든다 (결제 시 정리와 같게)
                saved.markDraftsDeleted(List.of(id));
                what = "새로 만듦(이미 결제한 조합 → 임시 저장에 안 보임) " + id;
            } else {
                what = "새로 만듦 " + id;
            }
        } else {
            id = found.get().savedCombinationId();
            saved.lockMany(List.of(id));
            long currentVersion = saved.sourceVersion(id);
            if (e.hasComposition() && e.version() > currentVersion) {
                saved.replaceComposition(id, e.situationKey(), e.title(), e.mode(), e.servings(), e.imageUrl(),
                        e.version());
                insertItems(id, e.items());
                what = "구성 갱신 " + id;
            } else if (e.version() < currentVersion) {
                what = "구버전 → 구성 무시 " + id;
            } else {
                what = "구성 그대로 " + id;
            }
            // 저장 여부의 순서는 version이 아니라 occurredAt으로 본다 (#258). version은 구성이 바뀔 때만 오르고,
            // 삭제(ORD-021·024)는 order에서 일어나 version과 관계가 없다.
            // 마지막으로 저장 여부를 반영한 시각보다 오래된 SAVE·UNSAVE는 무시한다: 늦게 온 예전 SAVE가 삭제를 되돌리지 않게.
            // 같은 시각이면 반영한다. DRAFT는 저장 여부를 바꾸지 않으니 보지 않는다.
            boolean changesSaved = save || e.action().equals("UNSAVE");
            OffsetDateTime at = stateTime(e);
            Optional<OffsetDateTime> lastState = changesSaved ? saved.savedStateAt(id) : Optional.empty();
            if (changesSaved && lastState.isPresent() && at.isBefore(lastState.get())) {
                what += ", 저장 여부는 " + Times.iso(lastState.get()) + "보다 오래된 " + e.action() + " → 무시";
            } else if (save) {
                saved.setSaved(List.of(id), true); // 구버전이어도 저장 여부는 반영
                saved.recordSavedState(List.of(id), at);
                what += ", 저장";
            } else if (e.action().equals("UNSAVE")) {
                // 임시 저장으로 돌리지 않고 삭제 (김민서 C-01·M-04 문서 12/24판: S-08에는 저장 해제가 없고
                // 저장이 풀리는 경우는 삭제뿐). 보내지 않기로 했지만 오면 ORD-021 saved=false와 같게 처리한다
                saved.markDeleted(List.of(id));
                saved.recordSavedState(List.of(id), at);
                what += ", 삭제";
            }
        }
        return what;
    }

    /** 저장 여부를 바꾼 시각 = 이벤트의 occurredAt. 지금보다 미래면(시계 차이) 지금으로 줄여 뒤의 삭제를 막지 않게 한다. */
    private static OffsetDateTime stateTime(CombinationSavedEvent e) {
        OffsetDateTime now = Times.now();
        OffsetDateTime occurred = e.occurredTime();
        return occurred.isAfter(now) ? now : occurred;
    }

    private void insertItems(String id, List<CombinationSavedEvent.Item> items) {
        for (CombinationSavedEvent.Item i : items) {
            saved.insertItem(Ids.newId(), id, i.productId(), i.skuId(), i.role(), i.quantity(), null);
        }
    }

    private static OffsetDateTime draftSince() {
        return Times.now().minusDays(MyCombinationService.DRAFT_KEEP_DAYS);
    }

    /** 1시간마다 7일 지난 임시 저장을 삭제 상태로 바꾼다 (목록에서는 만료 즉시 안 보인다). 개수 제한은 없다. */
    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1H")
    public void removeExpiredDrafts() {
        for (String userId : saved.findUsersWithExpiredDrafts(draftSince())) {
            Integer removed = tx.execute(status -> {
                saved.lockUser(userId);
                return saved.markDraftsDeleted(saved.findExpiredDrafts(userId, draftSince()));
            });
            log.info("만료된 임시 저장 {}개 삭제 상태로 user={}", removed, userId);
        }
    }
}
