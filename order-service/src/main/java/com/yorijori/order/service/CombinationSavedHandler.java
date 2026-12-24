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
     *    SAVE → 저장 (같은 상황의 다른 저장 조합은 임시 저장으로 [가정]), UNSAVE → 삭제(임시 저장으로 돌리지 않음), DRAFT → 그대로
     * ⑤ 임시 저장 개수 제한은 없다 (팀 결정, 명세 EVT-005의 5개 문장은 combination 담당이 고칠 예정).
     *    7일 지난 것은 1시간마다 removeExpiredDrafts가 삭제 상태로 바꾼다 (행은 지우지 않음, 팀 명세 ORD-023)
     *    삭제 상태인 임시 저장에 DRAFT가 와도 숨은 채로 구성만 갱신, SAVE가 오면 되살려 저장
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
            what = "새로 만듦 " + id;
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
            // TODO(EVT-005 순서 기준, combination 담당과 합의 후): 늦게 온 예전 SAVE가 그 뒤의 삭제를 되돌린다.
            //  마지막으로 반영한 저장 여부의 occurredAt을 남기고 그보다 오래된 SAVE·UNSAVE는 무시해야 한다.
            //  ORD-021·024로 바꿀 때도 같은 값을 갱신해야 한다. 명세에 순서 기준이 없어 다음 PR에서 다룬다.
            if (save) {
                saved.setSaved(List.of(id), true); // 구버전이어도 저장 여부는 반영
                what += ", 저장";
            } else if (e.action().equals("UNSAVE")) {
                // 임시 저장으로 돌리지 않고 삭제 (김민서 C-01·M-04 문서 12/24판: S-08에는 저장 해제가 없고
                // 저장이 풀리는 경우는 삭제뿐). 보내지 않기로 했지만 오면 ORD-021 saved=false와 같게 처리한다
                saved.markDeleted(List.of(id));
                what += ", 삭제";
            }
        }
        if (save) {
            saved.unsaveOthersInSituation(e.userId(), id);
        }
        return what;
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
