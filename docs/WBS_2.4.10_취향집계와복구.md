# WBS 2.4.10 취향 채널별 집계와 장애 후 상태 재구축

[이슈 #218](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/218) · preference-service

## 정상 집계

확정 스와이프, 홈 범위 변경에 따른 확정, 실제 찜 변경 시 사용자 행 잠금 안에서 원본과 저널을 쓴 뒤 일별 집계를 갱신한다. 실패하면 같은 트랜잭션의 원본 변경도 롤백한다. Pending, 취소, 노출, 단순 재전송은 집계하지 않는다.

PREF-I01과 동일한 `CombinationContextRepository.signals`와 `ContextActivity`를 사용한다. 각 채널에서 KST 활동일 기준 최근 7개 날짜만 보관한다. 같은 날의 관측은 모두 포함한다. 일별 행의 `last_event_ord`는 반영한 사용자 확정 순번 상한이다. 찜만 바뀌면 변경 순번만 증가한다.

| 채널 | 저장 내용 |
| --- | --- |
| 일반 | LIKE +1, TASTE_DISLIKE −1을 동결 속성에 균등 배분한다. 같은 상품·날짜의 활성 찜은 1.5에서 LIKE 합을 뺀 양수만 찜의 동결 속성에 배분한다. |
| 가격 | PRICE_DISLIKE의 원래 부문·상품 유형과 금액을 보관한다. 분류가 없는 과거 관측은 7일 선정 전에 제외한다. |
| GENERAL_MODAL | 확정 이벤트 ID, 상품, 동결 속성, 상품판, 사전판을 보관한다. 일반 채널의 분모와 합계에는 넣지 않는다. |

## 사전 전환과 이전 신호 (#357)

추천 속성 ID의 의미는 사전판마다 다를 수 있다. 검수된 대응표가 없으므로 이전 판의 신호를 변환하지 않고 계산에서만 제외한다. 이전에는 이런 신호가 하나라도 있으면 홈 개인화 공급 전체가 대기했다.

- 기준은 `dictionary_version`이 적용 중인 사전과 같은지 하나다. LIKE, TASTE_DISLIKE, PRICE_DISLIKE, GENERAL_MODAL, 활성 찜에 똑같이 적용한다. 속성을 쓰지 않는 가격 신호도 예외가 아니다.
- `CombinationContextRepository.signals`가 채널별 7개 날짜를 고르기 전에 제외한다. 홈 개인화, PREF-I01, 일별 집계와 재구축이 모두 이 조회를 쓴다. 홈은 메모리 추천판의 사전, 나머지는 `catalog_replica_state`의 사전을 기준으로 한다.
- 찜 중복 보정은 남은 신호끼리만 한다. 같은 상품·날짜라도 LIKE가 제외되면 현재 판의 찜은 1.5 전체를 반영한다.
- 원장, 찜 이력, 저널, 확정 순번, 좋아요 수, 해금 상태는 바꾸지 않는다. 신호가 전부 제외되면 행동 점수는 0이고 개인화 공급은 계속된다. `product_day_contribution`은 근거마다 사전판을 함께 적는 원본 기준 기록이므로 거르지 않는다.
- 못 먹어요와 알레르기는 이 조회의 대상이 아니다. 이전 사전의 재료 제약은 [2.4.8](WBS_2.4.8_AI취향컨텍스트_1차.md)대로 계속 차단하고, 추천판 적재도 [2.4.11](WBS_2.4.11_추천판적재.md)대로 보류한다.

체크포인트 `state`에 집계에 쓴 `dictionaryVersion`을 기록한다. 현재 사전과 다르거나 기록이 없는 이전 체크포인트는 순번·권위 판 검증의 시작점으로만 쓰고, 일별 집계는 원장에서 다시 계산한다. 컬럼과 `format_version`은 그대로다. d1 → d2 → d1로 되돌리면 d1 신호로 같은 결과가 복원된다.

사전 전환 시 전체 사용자를 일괄 재계산하지 않는다. 홈과 PREF-I01은 요청마다 원장을 읽어 바로 반영되고, 일별 집계 테이블은 사용자의 다음 확정·찜 변경이나 `rebuild` 때 바뀐다. 적용 중인 추천판이 없을 때 갱신하면 일별 집계가 비며, 추천판이 돌아온 뒤 다음 갱신에서 복원된다.

### 제외 건수 확인

`signals` 결과의 `excluded`에 행동별 건수가 담긴다. 로그 문구는 `사전 불일치 신호 제외`이며 사용자 ID는 남기지 않는다. 체크포인트를 저장할 때 INFO(`source=CHECKPOINT`)로 남긴다. 조회마다 반복되는 홈(`source=HOME`)과 PREF-I01(`source=PREF-I01`)은 DEBUG다. 건수는 계산 한 번의 값이므로 로그를 합산하지 않는다. 가격 분류가 없어 먼저 빠진 관측은 포함하지 않는다.

전체 현황은 preference DB에서 다음으로 확인한다.

```sql
WITH evidence AS (
    SELECT s.user_id, s.action_type, s.dictionary_version
    FROM preference.swipe_action s JOIN preference.user_preference u USING (user_id, preference_epoch)
    WHERE s.status = 'CONFIRMED'
      AND s.action_type IN ('LIKE', 'TASTE_DISLIKE', 'PRICE_DISLIKE', 'GENERAL_MODAL')
      AND (s.action_type <> 'PRICE_DISLIKE'
           OR (s.department_id ~ '[^[:space:]]' AND s.product_type_id ~ '[^[:space:]]'))
    UNION ALL
    SELECT a.user_id, 'WISH', a.dictionary_version
    FROM preference.wishlist w
    JOIN preference.wishlist_event a ON a.event_id = w.active_add_event_id
        AND a.user_id = w.user_id AND a.product_id = w.product_id AND a.event_type = 'ADD'
    JOIN preference.user_preference u ON u.user_id = a.user_id AND u.preference_epoch = a.preference_epoch
)
SELECT e.action_type, e.dictionary_version, count(*) AS signals, count(DISTINCT e.user_id) AS users
FROM evidence e
WHERE e.dictionary_version IS DISTINCT FROM
      (SELECT dictionary_version FROM preference.catalog_replica_state WHERE singleton)
GROUP BY 1, 2 ORDER BY 1, 2;
```

### 한계

- 사전을 바꾸면 이전 판에서 그냥 별로예요로 표시한 상품도 감점이 사라진다. 다시 노출될 수 있다.
- 이전 판의 신호를 새 판으로 옮기려면 검수된 속성 대응표와 별도 이행이 필요하다.

## 복구

서비스 내부에서 `ActivityService.rebuild(userId, expectedEpoch)`를 호출한다. 별도 HTTP API나 기동 시 전체 사용자 재생 작업은 추가하지 않았다. PREF-I01은 기존처럼 원본을 조회한다.

1. 사용자 행을 잠그고 세대 불일치와 탈퇴 차단 상태를 검사한다.
2. 같은 세대의 v1 체크포인트를 읽는다. 초기 세대에 체크포인트가 없으면 순번 0부터 재생한다. 초기화 이후에는 2.4.9가 기록한 빈 체크포인트가 기준이다. 이 기준이 사라지면 임의의 시작 순번을 만들지 않는다.
3. 변경 순번의 연속성, 권위 판의 증가, 확정 순번의 연속성과 행동 ID 순서를 검사한다. 구형 SCOPE의 확정 ID는 명령 영수증에서 찾는다. 영수증도 없으면 명시된 ID 사이에서 구형 SCOPE 건수만큼만 확정 원본을 순서대로 허용한다. 개별 SCOPE와 행동의 대응이 불명확해도 원본 행동별로 한 번씩 집계한다. 과거 저널은 수정하지 않는다.
4. 채널별 날짜를 원본에서 다시 선정하고 변경된 날짜와 새로 진입한 날짜를 계산한다. 찜 해제는 원래 ADD 날짜를 사용한다. 나머지 날짜는 같은 사전의 체크포인트일 때만 재사용한다. 상품별 기여는 같은 세대의 LIKE와 ADD 원본에서 다시 만든다.
5. 집계와 체크포인트를 함께 저장한다. 순번 공백, 잘못된 ID, 체크포인트 본문 검사값 불일치 시 복구를 중단하고 기존 데이터를 유지한다. 검사값은 우발적인 본문 손상을 확인하는 용도다.

첫 집계와 복구 성공 시 체크포인트를 저장한다. 이후 직전 저장에서 변경 순번이 32 이상 증가한 첫 집계 때 갱신한다. 32는 구현 기본값이다. 평상시에도 매번 최근 활동일을 원본에서 조회하고 일별 행을 교체하므로 대규모 이력의 지연 시간은 별도 측정이 필요하다.

## 검증

Java 17과 Docker에서 `./gradlew build`를 실행한다. PostgreSQL 18 테스트는 SwipePostgresTest, WishPostgresTest, CombinationContextPostgresTest, LegacySignalPostgresTest에서 확인한다. LegacySignalPostgresTest는 이전 사전 신호 1건이 섞인 공급, 채널별 7일 선정, 전량 제외, d1 → d2 → d1 전환, 증분 갱신과 전체 재구축의 일치를 다룬다. 실서비스 장애 주입, 대규모 성능, Identity 탈퇴 이벤트 전달은 검증 범위에 포함하지 않았다.
