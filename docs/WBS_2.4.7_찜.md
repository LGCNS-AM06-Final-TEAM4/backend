# WBS 2.4.7 찜과 LIKE 기여

[WBS 70행](https://docs.google.com/spreadsheets/d/1QUaSXXpdjc8veppYj1H6SUFwyQuC_sKAjVPCjSWDol4/edit#gid=1070010060&range=B70:J70) · [취향 API 26~30행](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102&range=A26:P30)

## 프론트 연동

모든 경로는 로그인 회원의 `/api/v1/wishes` 아래에 있다. 쓰기 요청에는 조회한 `Preference-Epoch`와 명령별 UUID인 `Idempotency-Key`를 보낸다. 응답의 epoch, authorityRevision, wishlistRevision은 정수 문자열이다.

| API | 요청 | 처리 |
|---|---|---|
| PREF-021 | PUT /{productId} | 이미 찜한 상품이면 기존 ADD와 판을 반환한다. |
| PREF-022 | DELETE /{productId} | If-Match 헤더에 wishTag의 따옴표까지 그대로 보낸다. |
| PREF-023 | GET ?categoryId=food&size=3 | 기본 20개, 1~100개. 전체는 categoryId 생략. 다음 페이지는 같은 필터와 nextCursor를 사용한다. |
| PREF-024 | POST /batch-delete | 현재 불러온 항목만 1~100개 선택한다. all, productIds, 중복 상품을 허용하지 않는다. |
| PREF-025 | GET /status?productIds=a&productIds=b | 최대 50개. 미찜이면 해제 식별자 3개는 null이다. |

선택 해제 요청과 성공 응답 예시

```json
{"targets":[{"productId":"a","activeAddEventId":"722b2cad-1c3f-472a-8ad0-466674361fdb","wishlistRevision":"3"}]}
```

```json
{"success":true,"data":{"removedCount":1,"wishCount":0,"epoch":"0","authorityRevision":"4"},"error":null}
```

실제 변경 시 사용자 판을 한 번 올린다. 홈에서 다음 요청의 expectedAuthorityRevision에 최신 판을 사용한다. 재시도 응답은 원래 처리 시점의 값이므로 더 최신인 로컬 판을 과거로 되돌리지 않는다. 찜은 Pending, 카드 위치, 해금 카운트를 변경하지 않는다.

## 일관성과 복구

- 사용자 행 잠금 안에서 세대, 명령 영수증, 등록 이벤트와 판을 검사한다. 같은 키로 다른 내용을 보내면 422다. 처리 결과가 불분명하면 원래 키와 본문으로 재시도한다.
- 새 명령으로 다시 해제할 때 마지막 ADD와 그 판, 연결된 REMOVE가 모두 확인되면 성공으로 처리하고 해제 수에서 제외한다. 재등록 충돌은 전체 409다.
- KST 활동일별로 같은 사용자·세대·상품의 확정 LIKE 합과 활성 찜 1.5 중 큰 값을 기록한다. 배분 근거에는 LIKE별 동결 속성, 찜의 동결 속성과 LIKE를 초과한 신호를 보존한다. 해제 시 원래 ADD 날짜만 다시 계산하며 초기화 전 기여를 복원하지 않는다. 추천 점수 계산은 후속 작업이다.
- 기존 V2 테이블을 사용한다. 찜 표시에는 적용된 상품 사본을 우선한다. 사본에 없는 ID만 CAT-I01로 최대 200개씩 보충하고 CAT-I06은 호출하지 않는다. 외부 호출은 사용자 행 잠금 밖에서 실행한다.
- 삭제 표식이나 notFoundIds는 신규 찜에서 404다. 기존 찜은 전체 목록과 전체 수에 남고 카테고리를 모르면 필터별 수에서 제외한다. 가격·이미지·품절은 null로 두고 해제 식별자를 유지한다. 호출 장애 또는 신규 등록에 필요한 사전 판 미확인은 503 PRODUCT_LOOKUP_UNAVAILABLE이다. 해제와 상태 조회에는 Catalog가 필요 없다.

## 검증과 연동 범위

Java 17, Docker PostgreSQL 18에서 `./gradlew build`를 실행한다. WishPostgresTest는 MockMvc와 로컬 HTTP 서버로 OpenFeign의 경로·내부 인증 헤더·일괄 응답을 검사한다. SwipePostgresTest는 LIKE 확정 전후와 다음 날 해제를 검증한다.

실제 Gateway·Eureka·Catalog 연동과 2.4.11 실적재는 별도 검증 대상이다. CAT-I01 호출에는 INTERNAL_API_KEY가 필요하다. 기본은 Eureka이며 clients.catalog.url로 주소를 지정할 수 있다. 인프라 담당자 협의 여부는 확인되지 않았다. 목록은 정확한 필터별 수를 위해 사용자의 전체 찜 상품을 조회하므로 대량 보유 시 비용을 실데이터로 점검한다.
