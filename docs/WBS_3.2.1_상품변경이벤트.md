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

- **상품별 `sourceRevision`**: 받는 쪽은 저장한 값보다 클 때만 반영한다. 보낼 때마다 `product.source_revision`과 마지막으로 보낸 값 중 큰 값에 1을 더한다. 적재 SQL이 `product.source_revision`을 올리지 않아 모두 0이기 때문이다. 따라서 이벤트의 `sourceRevision`은 API-CAT-I01·I03의 `sourceRevision`이나 I05·I06의 `productVersion`과 같은 번호가 아니다.
  - **preference 구독(3.3.5) 전에 정할 것**: preference는 사본의 `source_revision`이 추천판의 `productVersion`과 같을 때만 홈에 상품을 보여 주고, 추천판을 적용할 때 사본의 값이 더 크면 거부한다. 이벤트의 `sourceRevision`을 그 열에 그대로 저장하면 상품이 홈에서 빠지고 추천판 적용도 실패한다. catalog가 알릴 때 `product.source_revision`도 함께 올려 번호를 하나로 맞출지, preference가 이벤트 번호를 따로 저장할지 정해야 한다.
- **봉투의 `aggregateRevision`**: 이벤트마다 1씩 커지는 발행 번호다. 상품의 판이 아니므로 이 값으로 이벤트를 통째로 버리면 안 된다. `aggregateId`는 `catalogVersion`(최대 64자)이다.

## 이벤트를 놓쳤을 때

`outbox_event`에 보낸 이벤트가 남아 있어 같은 `eventId`로 다시 보낼 수 있다. 이미 받은 서비스는 중복으로 걸러 낸다. catalog 스키마에서 실행한다.

```sql
UPDATE outbox_event SET published_at = NULL, attempt_count = 0 WHERE event_id = '...';
```

## 받는 서비스별 대조 결과

2026-12-30, 별도로 띄운 PostgreSQL·Valkey에 상품 데이터 v2.0.3(14,431개)을 적재 SQL로 넣고 확인했다. order와 community는 실제 서버를, combination은 실제 구독 코드를 실행했다. 이름, 정가, 판매가, 품절, 알레르기 개수, 삭제 여부를 원본과 비교했다.

| 상황 | order | community | combination | preference |
|---|---|---|---|---|
| 첫 발행 14,431개(이벤트 145건) | 일치 | 일치 | 일치 | 구독 코드 없음 |
| 가격 100개, 품절 50개 변경, 15개 삭제 | 일치 | 일치 | 일치 | 〃 |
| 중복: 같은 이벤트 145건 다시 보냄 | 모두 무시 | 모두 무시 | 모두 무시 | 〃 |
| 역순: 예전 내용 145건을 새 `eventId`로 보냄 | 되돌아간 값 없음 | 되돌아간 값 없음 | 되돌아간 값 없음 | 〃 |
| 삭제한 10개 복구 | 일치 | 일치 | 일치 | 〃 |
| 받는 쪽이 꺼진 동안 100개 변경 | 켜진 뒤 일치 | 켜진 뒤 일치 | 켜진 뒤 일치 | 〃 |
| 누락: 스트림에서 이벤트 1건(20개)을 지움 | 20개 어긋남, 다시 보내면 일치 | 같음 | 같음 | 〃 |

누락을 자동으로 찾는 기능은 없다. AWS에서는 아직 확인하지 않았다.

## 확인

`./gradlew :catalog-service:test --tests "*ProductChangedEventPostgresTest"` (Docker 필요)
