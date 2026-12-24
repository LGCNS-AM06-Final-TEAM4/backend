# WBS 2.3.6 상품 일괄 조회와 검증용 재고

2026-12-23 구현 요청에 따라 [WBS 58행](https://docs.google.com/spreadsheets/d/1QUaSXXpdjc8veppYj1H6SUFwyQuC_sKAjVPCjSWDol4/edit#gid=1070010060&range=B58:J58)과 [상품 API 14·17행](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103&range=A14:P17)을 적용했다. 기존 V2 테이블을 사용한다. 공유 API·ERD 변경은 없다.

## CAT-I01 · POST /internal/v1/products/batch

[PR #133 리뷰](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/133#issuecomment-7973698403)에 따라 CAT-I01과 CAT-I04는 단일 `X-Internal-Key` 헤더를 서버의 `INTERNAL_API_KEY`와 비교한다. 서버 키가 비어 있거나 요청 키가 누락·중복·불일치하면 401을 반환한다. Principal과 역할은 검사하지 않는다. 공유 키만으로 호출 서비스를 구별할 수 없으므로 내부망 접근 제한과 재고 검증 환경 격리를 유지한다.

요청 예시 `{"productIds":["01","3","1","2","missing","01"]}`. 1~200개 입력을 먼저 검증한 뒤 최초 등장 순서로 중복을 제거한다. 아래 테스트에서 items는 01, 1, 2이고 notFoundIds는 삭제된 3과 미등록 missing이다. 기존 상세 조회와 동일하게 deleted_at으로 조회 가능 여부를 판단한다.

### 상품·SKU 매핑 및 검증값

CatalogOperationsPostgresTest의 격리 데이터다. 금액 단위는 원이다.

| product_id | 상품 정가 / 판매가 | 상품 판매 상태 | sku_id | 옵션 단가 | 옵션 판매 상태 | 초기 가용 수량 |
|---|---|---|---|---|---|---|
| 01 | 1000 / 790 | ON_SALE | a | 850 | ON_SALE | 1 |
| 01 | 1000 / 790 | ON_SALE | b | 900 | SOLD_OUT | 미확인 |
| 01 | 1000 / 790 | ON_SALE | c | 미확인 | UNKNOWN | 행 없음 |
| 1 | 미확인 / 미확인 | UNKNOWN | 없음 | — | — | — |
| 2 | 100 / 90 | SOLD_OUT | 없음 | — | — | — |

- CAT-I01의 price와 discountPrice는 각각 product.list_price_krw와 product.price_krw다. 할인율은 두 값에서 계산한다. 금액·이미지 누락만으로 상품을 제외하지 않는다.
- CAT-001의 options는 product_option.product_id로 연결한다. SKU별 단가는 product_option.price_krw이고 상품 판매가로 대체하지 않는다. 상품과 옵션 중 하나라도 품절이면 옵션은 품절이다. CAT-I01은 옵션이나 결제 확정 금액을 제공하지 않는다. 옵션 목록 확장은 주문 담당자와 응답 계약 합의 후 별도로 진행한다.
- 대표 이미지 다음에 정렬된 GALLERY를 중복 없이 제공한다. imageVersion은 이 주소 목록의 SHA-256이고 이미지가 없으면 null이다(2.3.10에서 변경). 재료와 속성은 dictionary_release.status가 PUBLISHED인 판만 조회한다. 대표 재료도 활성·발행 조건을 만족해야 semanticId를 제공한다. 발행된 대표 재료의 판 또는 발행된 연결 데이터의 유일한 판만 사용한다. 판이 혼재하고 대표 판도 없으면 판은 null, 재료와 속성은 빈 목록이다. 빈 목록으로 알레르기 안전을 판정할 수 없다.

## CAT-I04 · POST /internal/v1/inventory/operations

격리 PostgreSQL에서만 inventory-test 프로필을 사용한다. 일반 프로필에는 엔드포인트가 없다. 검증용 주문 호출에도 동일한 내부 공유 키가 필요하다. 테스트 초기 데이터는 Testcontainers에만 삽입한다. 공개 주문, 실결제, 판매 상태, 공용 이벤트를 변경하지 않는다.

요청 예시 `{"commandId":"r","orderId":"order","operationType":"RESERVE","items":[{"skuId":"a","quantity":1}]}`

| 시나리오 | 가용 / 예약 / 버전 | 결과 |
|---|---|---|
| 초기 1개에서 2개 요청 | 1 / 0 / 0 | INSUFFICIENT |
| 1개 예약 | 0 / 1 / 1 | RESERVED |
| 타 주문이 같은 SKU 예약 시도 | 0 / 1 / 1 | SOLD_OUT |
| 예약 후 모의 성공으로 확정 | 0 / 0 / 2 | COMMITTED |
| 예약 후 모의 실패로 해제 | 1 / 0 / 2 | RELEASED |

명령별 트랜잭션 잠금 → 기존 결과 확인 → 주문별 잠금 → 예약 이력 검사 → SKU 행 잠금과 조건부 갱신 → 결과 기록 순으로 처리한다. 확정·해제는 최초 예약과 동일한 SKU·전체 수량만 허용한다. 결과 저장 실패 시 재고도 롤백한다. 단계마다 새 commandId를 사용하고 응답 유실·처리 중에는 같은 명령을 재전송한다. 부족·품절도 최초 수량과 버전을 유지한다.

## 재현

Java 17과 Docker에서 `./gradlew :catalog-service:test --tests "*CatalogOperationsPostgresTest" --rerun-tasks`를 실행한다. Docker가 없으면 PostgreSQL 테스트가 생략되므로 XML의 skipped를 확인한다. 일반 프로필의 경로 차단은 CatalogServiceApplicationTests가 검증한다. 실제 주문 서비스와의 모의 결제 및 양쪽 로그 대조는 2.3.7 연동 검증에 남는다.
