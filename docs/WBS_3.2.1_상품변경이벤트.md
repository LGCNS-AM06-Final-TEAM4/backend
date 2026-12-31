# WBS 3.2.1 상품 변경 이벤트(EVT-006) 발행

공유 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=110)의 "서비스 간 연동" EVT-006을 따른다. 스트림은 `catalog-events`, eventType은 `ProductChanged`이고 [common-event](../common-event/README.md)로 발행한다.

## 언제 보내나

상품 적재 SQL은 DB에 직접 넣으므로 적재하면서 이벤트를 남길 수 없다. 그래서 catalog-service가 시작 1분 뒤부터 10분마다 지금 상품과 마지막으로 알린 내용(`product_change_state`)을 비교하고, 바뀐 상품이 있으면 이벤트와 알린 내용을 한 트랜잭션에 저장한다.

| 상황 | changeType |
|---|---|
| 처음 알리는 상품, 삭제를 알린 뒤 다시 살아난 상품 | CREATED |
| 이벤트에 싣는 값이 바뀐 상품 | UPDATED |
| `deleted_at`이 있거나 행이 사라진 상품 | DELETED |

- 배포한 뒤 첫 비교에서는 알린 기록이 없어 이미 적재된 상품이 모두 CREATED로 나간다.
- `catalog_version`만 바뀐 상품은 보내지 않는다.
- 끄려면 `PRODUCT_CHANGED_PUBLISH_SCHEDULE_ENABLED=false`로 둔다.

## 내용

- 이벤트 하나에 상품을 100개까지 담는다. `catalogVersion`이 다르면 이벤트를 나눈다.
- 값은 API-CAT-I01과 같다. `price`는 정가, `discountPrice`는 판매가다. 모르는 가격과 판매 상태는 null이며 0이나 판매 중으로 바꾸지 않는다.
- DELETED는 `productId`, `changeType`, `sourceRevision`만 있다.
- `eventId`는 공통 봉투에만 있다.
- 받는 쪽이 거부하는 값(음수·소수 가격, 음수 리뷰 수·평점, 100자가 넘는 `categoryLeaf`)은 null로 보낸다. 이름이 빈 상품은 보내지 않고 WARN 로그를 남긴다.

## 순서를 가리는 번호

- **상품별 `sourceRevision`**: 받는 쪽은 저장한 값보다 클 때만 반영한다. 보낼 때마다 `product.source_revision`과 마지막으로 보낸 값 중 큰 값에 1을 더하고, 이벤트를 남기는 트랜잭션에서 `product.source_revision`도 같은 값으로 올린다. 그래서 API-CAT-I01·I03의 `sourceRevision`, I05·I06의 `productVersion`과 같은 번호다. (2026-12-30 김예준·류지범 합의)
  - `updated_at`도 함께 바꿔 변경분 조회(I03 `updatedSince`)에 나온다.
  - **번호는 작아지지 않는다.** 적재 SQL은 번호를 0으로 넣는다. 상품을 지우고 다시 적재하거나 번호를 통일하기 전에 알린 상품은, 내용이 같으면 이벤트 없이 마지막 번호로 되돌리고 내용이 다르면 그다음 번호로 알린다.
- **봉투의 `aggregateRevision`**: 이벤트마다 1씩 커지는 발행 번호다. 상품의 판이 아니므로 이 값으로 이벤트를 통째로 버리면 안 된다. `aggregateId`는 `catalogVersion`(최대 64자)이다.

## 추천판을 이어서 발행한다

번호를 올리면 홈 표시(I06)의 번호가 바로 바뀐다. 취향 서비스는 자기 사본과 번호가 다른 상품이 낀 카드 묶음을 내보내지 않으므로(503), 새 추천판(I05)이 빨리 나와야 한다. 그래서 `CatalogPublishScheduler`가 한 작업에서 이벤트를 남긴 뒤 추천판을 발행한다.

- 이벤트 단계가 실패하거나 다른 서버가 실행 중이면 이번에는 추천판을 발행하지 않는다. 옛 번호로 만든 추천판을 내지 않기 위해서다. 10분 뒤 다시 확인한다.
- 추천판을 발행할 수 없는 데이터여도 이벤트는 나간다. 이때 바뀐 상품이 낀 묶음은 데이터를 고쳐 추천판이 나올 때까지 503이다. 로그 `추천용 발행판을 만들 수 없습니다`를 확인한다.
- 두 단계 사이에 상품이 바뀌거나 여러 서버가 겹쳐 추천판 발행을 건너뛰면 다음 확인 때(최대 10분) 맞춰진다.
- 두 작업은 `PRODUCT_CHANGED_PUBLISH_SCHEDULE_ENABLED`, `RECOMMENDATION_PUBLISH_SCHEDULE_ENABLED`로 따로 끌 수 있다. 추천판만 끄면 번호가 바뀐 상품이 홈에 나오지 못하므로 함께 켜거나 끈다.

## 이벤트를 놓쳤을 때

`outbox_event`에 보낸 이벤트가 남아 있어 같은 `eventId`로 다시 보낼 수 있다. 이미 받은 서비스는 중복으로 걸러 낸다. catalog 스키마에서 실행한다.

```sql
UPDATE outbox_event SET published_at = NULL, attempt_count = 0 WHERE event_id = '...';
```

## 받는 서비스별 대조 결과

2026-12-30, 별도로 띄운 PostgreSQL·Valkey에 상품 데이터 v2.0.3(14,431개)을 적재 SQL로 넣고 확인했다. order와 community는 실제 서버를, combination은 실제 구독 코드를 실행했다. 이름, 정가, 판매가, 품절, 알레르기 개수, 삭제 여부를 원본과 비교했다.

| 상황 | order | community | combination | preference |
|---|---|---|---|---|
| 첫 발행 14,431개(이벤트 145건) | 일치 | 일치 | 일치 | 아래 표 |
| 가격 100개, 품절 50개 변경, 15개 삭제 | 일치 | 일치 | 일치 | 〃 |
| 중복: 같은 이벤트 145건 다시 보냄 | 모두 무시 | 모두 무시 | 모두 무시 | 〃 |
| 역순: 예전 내용 145건을 새 `eventId`로 보냄 | 되돌아간 값 없음 | 되돌아간 값 없음 | 되돌아간 값 없음 | 〃 |
| 삭제한 10개 복구 | 일치 | 일치 | 일치 | 〃 |
| 받는 쪽이 꺼진 동안 100개 변경 | 켜진 뒤 일치 | 켜진 뒤 일치 | 켜진 뒤 일치 | 〃 |
| 누락: 스트림에서 이벤트 1건(20개)을 지움 | 20개 어긋남, 다시 보내면 일치 | 같음 | 같음 | 〃 |

### preference (번호 통일 뒤)

2026-12-31, 이 변경의 catalog와 PR #430의 preference를 실제로 띄워 상품 데이터 v2.0.3(14,430개)으로 확인했다. 구독과 추천판 수신을 켜고 추천판 확인 간격은 5초로 줄였다(기본 60초). 단계마다 번호, 판매가, 품절, 삭제 여부를 원본과 비교했다.

| 상황 | 원본과 차이 | 홈 |
|---|---|---|
| 첫 발행(모두 0 → 1) | 0개 | 번호를 올리고 약 13초 뒤부터 나옴 |
| 바뀐 것 없음 | 0개, 새 이벤트 없음 | 계속 나옴 |
| 인기 1~3위의 품절, 가격 변경, 삭제 | 0개 | 바꾼 때부터 다음 확인까지 503, 그 뒤 바로 나옴 |
| 모든 번호를 0으로 되돌림(같은 내용 재적재) | 0개, 새 이벤트 없음, 추천판 그대로 | 되돌린 때부터 다음 확인까지 503, 그 뒤 바로 나옴 |
| preference 재시작 | 0개 | 나옴 |
| 재입고, 삭제 복구 | 0개 | 계속 나옴 |

중복·역순·누락은 preference로 실행하지 않았다.

누락을 자동으로 찾는 기능은 없다. AWS에서는 아직 확인하지 않았다.

## 확인

`./gradlew :catalog-service:test --tests "*ProductChangedEventPostgresTest" --tests "*CatalogPublishSchedulerTest"` (Docker 필요)
