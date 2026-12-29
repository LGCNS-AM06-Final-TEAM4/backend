package com.yorijori.order.service;

import com.yorijori.common.exception.BusinessException;
import com.yorijori.order.domain.OrderErrorCode;
import com.yorijori.order.dto.MyCombinationDto;
import com.yorijori.order.repository.PurchasedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository;
import com.yorijori.order.repository.SavedCombinationRepository.PurchaseLink;
import com.yorijori.order.repository.SavedCombinationRepository.SavedRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 김민서 C-01·M-04 문서 (2026-12-23): C-01 조합 삭제(ORD-021 saved=false)와 M-04 선택 삭제(ORD-024)는
 * 임시 저장으로 돌리지 않고 삭제한다. 저장 조합 상세·목록에도 결제·공유 여부를 준다.
 */
class MyCombinationServiceTest {

    private static final String USER = "user_1";
    private static final String OTHER = "user_2";
    private static final OffsetDateTime T1 = OffsetDateTime.of(2026, 12, 20, 1, 0, 0, 0, ZoneOffset.UTC);
    private static final OffsetDateTime T2 = OffsetDateTime.of(2026, 12, 22, 1, 0, 0, 0, ZoneOffset.UTC);

    private SavedCombinationRepository saved;
    private PurchasedCombinationRepository purchased;
    private ProductLookup products;
    private MyCombinationService service;

    @BeforeEach
    void setUp() {
        saved = mock(SavedCombinationRepository.class);
        purchased = mock(PurchasedCombinationRepository.class);
        products = mock(ProductLookup.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        when(products.lookupSnapshotFirst(any(), anyMap())).thenReturn(new ProductLookup.Result(Map.of(), false));
        when(products.lookup(any(), anyMap())).thenReturn(new ProductLookup.Result(Map.of(), false));
        service = new MyCombinationService(saved, purchased, products, tx, mock(ObjectMapper.class));
    }

    private static SavedRow row(String id, String owner, boolean isSaved) {
        return new SavedRow(id, owner, "c_" + id, "캠핑", null, isSaved);
    }

    // ---------------------------------------------------------------- ORD-024 선택 삭제

    @Test
    void 선택_삭제는_임시_저장으로_돌리지_않고_삭제_상태로_바꾼다() {
        when(saved.lockManyIncludingDeleted(List.of("sc1", "sc2")))
                .thenReturn(List.of(row("sc1", USER, true), row("sc2", USER, true)));
        when(saved.markDeleted(List.of("sc1", "sc2"))).thenReturn(2);
        when(saved.countTab(eq(USER), eq(true), any())).thenReturn(3);

        MyCombinationDto.BatchUnsaveResponse res =
                service.batchUnsave(USER, new MyCombinationDto.BatchUnsaveRequest(List.of("sc1", " sc2", "sc1")));

        assertThat(res.unsavedCount()).isEqualTo(2);
        assertThat(res.totalCount()).isEqualTo(3);
        verify(saved).markDeleted(List.of("sc1", "sc2"));
        verify(saved).recordSavedState(eq(List.of("sc1", "sc2")), any()); // #258: 삭제 시각을 남겨 늦은 SAVE를 막는다
        verify(saved, never()).setSaved(any(), anyBoolean());
    }

    @Test
    void 이미_삭제한_조합을_다시_삭제해도_오류_없이_0개() {
        // 이미 삭제된 행도 잠금 대상에 들어와 404가 나지 않는다
        when(saved.lockManyIncludingDeleted(List.of("sc1"))).thenReturn(List.of(row("sc1", USER, false)));
        when(saved.markDeleted(List.of("sc1"))).thenReturn(0);

        MyCombinationDto.BatchUnsaveResponse res =
                service.batchUnsave(USER, new MyCombinationDto.BatchUnsaveRequest(List.of("sc1")));

        assertThat(res.unsavedCount()).isZero();
    }

    @Test
    void 없는_ID가_섞이면_404이고_아무것도_안_지운다() {
        when(saved.lockManyIncludingDeleted(List.of("sc1", "nope"))).thenReturn(List.of(row("sc1", USER, true)));

        assertThatThrownBy(() -> service.batchUnsave(USER,
                new MyCombinationDto.BatchUnsaveRequest(List.of("sc1", "nope"))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.MY_COMBINATION_NOT_FOUND);
        verify(saved, never()).markDeleted(any());
    }

    @Test
    void 남의_조합이_섞이면_403이고_아무것도_안_지운다() {
        when(saved.lockManyIncludingDeleted(List.of("sc1", "sc9")))
                .thenReturn(List.of(row("sc1", USER, true), row("sc9", OTHER, true)));

        assertThatThrownBy(() -> service.batchUnsave(USER,
                new MyCombinationDto.BatchUnsaveRequest(List.of("sc1", "sc9"))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.FORBIDDEN);
        verify(saved, never()).markDeleted(any());
    }

    @Test
    void 아무것도_안_고르면_400() {
        assertThatThrownBy(() -> service.batchUnsave(USER, new MyCombinationDto.BatchUnsaveRequest(List.of(" "))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.EMPTY_SELECTION);
    }

    // ---------------------------------------------------------------- ORD-021 저장·삭제

    @Test
    void C01_조합_삭제는_삭제_상태로_바꾸고_DELETED를_돌려준다() {
        when(saved.lockManyIncludingDeleted(List.of("sc1"))).thenReturn(List.of(row("sc1", USER, true)));

        MyCombinationDto.SavedResponse res = service.setSaved(USER, "sc1", "SAVED", false);

        assertThat(res.saved()).isFalse();
        assertThat(res.status()).isEqualTo("DELETED");
        verify(saved).markDeleted(List.of("sc1"));
        verify(saved).recordSavedState(eq(List.of("sc1")), any()); // #258
        verify(saved, never()).setSaved(any(), anyBoolean());
    }

    @Test
    void 이미_삭제한_조합을_다시_삭제해도_같은_응답() {
        when(saved.lockManyIncludingDeleted(List.of("sc1"))).thenReturn(List.of(row("sc1", USER, false)));

        MyCombinationDto.SavedResponse res = service.setSaved(USER, "sc1", "SAVED", false);

        assertThat(res.status()).isEqualTo("DELETED");
    }

    @Test
    void 남의_조합은_삭제할_수_없다() {
        when(saved.lockManyIncludingDeleted(List.of("sc9"))).thenReturn(List.of(row("sc9", OTHER, true)));

        assertThatThrownBy(() -> service.setSaved(USER, "sc9", "SAVED", false))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.FORBIDDEN);
        verify(saved, never()).markDeleted(any());
    }

    @Test
    void 저장은_그_조합만_저장하고_같은_상황의_다른_조합은_건드리지_않는다() {
        when(saved.lockMany(List.of("sc1"))).thenReturn(List.of(row("sc1", USER, false)));

        MyCombinationDto.SavedResponse res = service.setSaved(USER, "sc1", "SAVED", true);

        assertThat(res.status()).isEqualTo("SAVED");
        verify(saved).setSaved(List.of("sc1"), true);
        verify(saved, org.mockito.Mockito.times(1)).setSaved(any(), anyBoolean()); // 다른 조합의 저장 여부는 안 바꿈
        verify(saved, never()).markDeleted(any());
    }

    @Test
    void 결제한_조합을_저장해도_같은_상황의_다른_저장_조합은_그대로() {
        // camping 결제 조합, 이어진 저장 조합 없음 → 새로 만든다. 다른 camping 조합은 지우거나 해제하지 않는다
        when(purchased.find("pc1")).thenReturn(Optional.of(purchase("FEED", "feed_1")));

        MyCombinationDto.SavedResponse res = service.setSaved(USER, "pc1", "PURCHASED", true);

        assertThat(res.saved()).isTrue();
        verify(saved).insertHead(anyString(), eq(USER), eq("pc1"), eq("camping"), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(),
                eq(true));
        verify(saved, never()).setSaved(any(), anyBoolean());
        verify(saved, never()).markDeleted(any());
    }

    private static PurchasedCombinationRepository.PurchasedRow purchase(String groupKind, String groupSource) {
        return new PurchasedCombinationRepository.PurchasedRow("pc1", USER, "캠핑", null, 2, "camping", T1,
                "g1", groupKind, groupSource, null);
    }

    @Test
    void 결제한_조합의_삭제는_이어진_저장_조합을_삭제한다() {
        when(purchased.find("pc1")).thenReturn(Optional.of(purchase("SAVED_COMBINATION", "sc1")));
        when(saved.find("sc1")).thenReturn(Optional.of(row("sc1", USER, true)));

        MyCombinationDto.SavedResponse res = service.setSaved(USER, "pc1", "PURCHASED", false);

        assertThat(res.savedCombinationId()).isEqualTo("sc1");
        verify(saved).markDeleted(List.of("sc1"));
        verify(saved).recordSavedState(eq(List.of("sc1")), any()); // #258
    }

    @Test
    void 결제한_조합의_삭제는_S08에서_만들던_임시_저장을_지우지_않는다() {
        when(purchased.find("pc1")).thenReturn(Optional.of(purchase("AI_COMBINATION", "c_ai")));
        when(saved.findBySource(USER, "c_ai")).thenReturn(Optional.of(row("sc_draft", USER, false)));

        service.setSaved(USER, "pc1", "PURCHASED", false);

        verify(saved, never()).markDeleted(any());
        verify(saved, never()).recordSavedState(any(), any()); // 바뀐 것이 없으니 시각도 남기지 않는다 (#258)
    }

    @Test
    void 인원을_모르는_결제_조합을_저장하면_인원을_1명으로_지어내지_않고_비워_둔다() {
        when(purchased.find("pc1")).thenReturn(Optional.of(new PurchasedCombinationRepository.PurchasedRow(
                "pc1", USER, "피드 조합", null, null, null, T1, "g1", "FEED", "feed_1", null)));

        service.setSaved(USER, "pc1", "PURCHASED", true);

        verify(saved).insertHead(anyString(), eq(USER), eq("pc1"), eq(SavedCombinationRepository.NO_SITUATION),
                eq("피드 조합"), eq("COOK"), org.mockito.ArgumentMatchers.isNull(), any(), eq(true));
    }

    @Test
    void 인원이_있는_결제_조합은_그_인원으로_저장한다() {
        when(purchased.find("pc1")).thenReturn(Optional.of(new PurchasedCombinationRepository.PurchasedRow(
                "pc1", USER, "피드 조합", null, 4, null, T1, "g1", "FEED", "feed_1", null)));

        service.setSaved(USER, "pc1", "PURCHASED", true);

        verify(saved).insertHead(anyString(), eq(USER), eq("pc1"), any(), any(), any(), eq(4), any(), eq(true));
    }

    // ---------------------------------------------------------------- ORD-025·023 결제·공유 여부

    @Test
    void 대표_구매_조합은_공유한_것을_먼저_아니면_최근_결제() {
        // 저장 조합별로 최근 결제 먼저 들어온다
        Map<String, PurchaseLink> picked = MyCombinationService.representativeLinks(List.of(
                new PurchaseLink("sc1", "pc_new", T2, null),
                new PurchaseLink("sc1", "pc_old", T1, "feed_1"),
                new PurchaseLink("sc2", "pc_a", T2, null),
                new PurchaseLink("sc2", "pc_b", T1, null)));

        assertThat(picked.get("sc1").purchaseCombinationId()).isEqualTo("pc_old");
        assertThat(picked.get("sc2").purchaseCombinationId()).isEqualTo("pc_a");
    }

    @Test
    void 결제하고_공유한_저장_조합의_상세는_공유_정보를_준다() {
        when(saved.find("sc1")).thenReturn(Optional.of(row("sc1", USER, true)));
        when(saved.findPurchaseLinks(USER, List.of("sc1")))
                .thenReturn(List.of(new PurchaseLink("sc1", "pc1", T1, "feed_1")));

        MyCombinationDto.DetailResponse res = service.detail(USER, "sc1", "SAVED");

        assertThat(res.saved()).isTrue();
        assertThat(res.purchased()).isTrue();
        assertThat(res.purchaseCombinationId()).isEqualTo("pc1");
        assertThat(res.purchasedAt()).isEqualTo("2026-12-20T01:00:00Z");
        assertThat(res.shared()).isTrue();
        assertThat(res.feedId()).isEqualTo("feed_1");
    }

    @Test
    void 결제하지_않은_저장_조합의_상세는_결제_공유_정보가_비어_있다() {
        when(saved.find("sc1")).thenReturn(Optional.of(row("sc1", USER, true)));
        when(saved.findPurchaseLinks(USER, List.of("sc1"))).thenReturn(List.of());

        MyCombinationDto.DetailResponse res = service.detail(USER, "sc1", "SAVED");

        assertThat(res.purchased()).isFalse();
        assertThat(res.purchaseCombinationId()).isNull();
        assertThat(res.purchasedAt()).isNull();
        assertThat(res.shared()).isFalse();
        assertThat(res.feedId()).isNull();
    }

    @Test
    void 삭제한_저장_조합의_상세는_404() {
        when(saved.find("sc1")).thenReturn(Optional.empty()); // find는 삭제 상태를 뺀다

        assertThatThrownBy(() -> service.detail(USER, "sc1", "SAVED"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(OrderErrorCode.MY_COMBINATION_NOT_FOUND);
    }

    @Test
    void 저장한_조합_목록_항목에_결제_공유_여부가_있다() {
        when(saved.countTab(eq(USER), eq(true), any())).thenReturn(2);
        when(saved.findTab(eq(USER), eq(true), any(), any(), any(), eq(21))).thenReturn(List.of(
                new SavedCombinationRepository.ListRow("sc1", "c1", "가", null, T2, T2, T2),
                new SavedCombinationRepository.ListRow("sc2", "c2", "나", null, T1, T1, T1)));
        when(saved.findItemsOf(List.of("sc1", "sc2"))).thenReturn(List.of());
        when(saved.findPurchaseLinks(USER, List.of("sc1", "sc2")))
                .thenReturn(List.of(new PurchaseLink("sc1", "pc1", T1, "feed_1")));

        MyCombinationDto.ListResponse res = service.list(USER, "SAVED", null, null);

        List<?> items = res.items();
        MyCombinationDto.SavedItem first = (MyCombinationDto.SavedItem) items.get(0);
        MyCombinationDto.SavedItem second = (MyCombinationDto.SavedItem) items.get(1);
        assertThat(first.purchased()).isTrue();
        assertThat(first.shared()).isTrue();
        assertThat(second.purchased()).isFalse();
        assertThat(second.shared()).isFalse();
    }

    // ---------------------------------------------------------------- WBS 2.6.9 대표 사진 대신 쓸 상품 사진

    @Test
    void 저장한_조합_목록은_대표_사진과_함께_구성_순서대로_첫_상품_사진을_준다() {
        when(saved.countTab(eq(USER), eq(true), any())).thenReturn(2);
        when(saved.findTab(eq(USER), eq(true), any(), any(), any(), eq(21))).thenReturn(List.of(
                new SavedCombinationRepository.ListRow("sc1", "c1", "가", "https://s3/feed/deleted.jpg", T2, T2, T2),
                new SavedCombinationRepository.ListRow("sc2", "c2", "나", "https://s3/feed/deleted2.jpg", T1, T1, T1)));
        // sc1: 1번 상품 사진 있음. sc2: 1번 상품 사진 없음 → 2번
        when(saved.findItemsOf(List.of("sc1", "sc2"))).thenReturn(List.of(
                new SavedCombinationRepository.ItemRow("sc1", "p1", 1, null),
                new SavedCombinationRepository.ItemRow("sc1", "p2", 1, null),
                new SavedCombinationRepository.ItemRow("sc2", "p3", 1, null),
                new SavedCombinationRepository.ItemRow("sc2", "p2", 1, null)));
        when(saved.findPurchaseLinks(USER, List.of("sc1", "sc2"))).thenReturn(List.of());
        when(products.lookup(any(), anyMap())).thenReturn(new ProductLookup.Result(Map.of(
                "p1", new ProductLookup.Shown("상품1", "https://img/p1.jpg", 1000, null, false),
                "p2", new ProductLookup.Shown("상품2", "https://img/p2.jpg", 2000, null, false),
                "p3", new ProductLookup.Shown("상품3", null, 3000, null, false)), false));

        List<?> items = service.list(USER, "SAVED", null, null).items();

        MyCombinationDto.SavedItem first = (MyCombinationDto.SavedItem) items.get(0);
        MyCombinationDto.SavedItem second = (MyCombinationDto.SavedItem) items.get(1);
        assertThat(first.imageUrl()).isEqualTo("https://s3/feed/deleted.jpg");
        assertThat(first.fallbackImageUrl()).isEqualTo("https://img/p1.jpg");
        assertThat(second.imageUrl()).isEqualTo("https://s3/feed/deleted2.jpg");
        assertThat(second.fallbackImageUrl()).isEqualTo("https://img/p2.jpg");
    }

    @Test
    void 구성_상품_사진이_모두_없으면_대신_쓸_사진은_null() {
        when(saved.countTab(eq(USER), eq(false), any())).thenReturn(1);
        when(saved.findTab(eq(USER), eq(false), any(), any(), any(), eq(21))).thenReturn(List.of(
                new SavedCombinationRepository.ListRow("sc1", "c1", "가", null, T2, T2, T2)));
        when(saved.findItemsOf(List.of("sc1"))).thenReturn(List.of(
                new SavedCombinationRepository.ItemRow("sc1", "p1", 1, null)));
        when(products.lookup(any(), anyMap())).thenReturn(new ProductLookup.Result(Map.of(
                "p1", new ProductLookup.Shown("상품1", null, 1000, null, false)), false));

        MyCombinationDto.DraftItem item =
                (MyCombinationDto.DraftItem) service.list(USER, "DRAFT", null, null).items().get(0);

        assertThat(item.fallbackImageUrl()).isNull();
    }
}
