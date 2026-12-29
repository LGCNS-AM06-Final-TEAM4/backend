# WBS 2.3.10 일반 상품 사본 순회와 홈 상품 표시 조회

공유 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103)의 API-CAT-I03, API-CAT-I06을 따른다. 둘 다 `X-Internal-Key`가 없거나 틀리면 401 UNAUTHORIZED다. 추천용 스냅샷(API-CAT-I05)은 별도 작업이다. 테이블은 바꾸지 않았다.

## API-CAT-I03 · GET /internal/v1/products

`?updatedSince=2026-12-22T00:00:00Z&size=500`, 다음 페이지는 `?cursor=...`

- 항목은 API-CAT-I01과 같고 `deletedAt`을 더한다. 삭제된 상품도 전체 조회와 변경분 조회에 모두 들어간다.
- 상품 ID 순서로 읽어 한 번의 순회에서 같은 상품이 두 번 나오지 않는다.
- `updatedSince`는 그 시각과 같은 변경도 포함한다. 순회 도중 바뀐 상품은 이미 지나갔을 수 있고, `updated_at`에는 저장이 끝난 시각이 아니라 저장을 시작한 시각이 들어간다. 그래서 받는 쪽은 다음 변경분을 **이전 순회를 시작한 시각보다 상품 적재에 걸리는 시간 이상 앞선 시각**부터 조회한다. 같은 상품을 다시 받아도 결과는 같다. 10분 걸리는 적재가 있으면 10분 넘게 겹쳐야 한다.
- 커서에 `updatedSince`가 들어 있어 다음 요청에는 `cursor`만 보내면 된다. 함께 보냈는데 값이 다르면 400이다. `size`는 1~500, 기본 500이다.
- 상품, 이미지, 알레르기, 재료, 속성을 바꾸거나 상품을 삭제하는 쪽은 `product.updated_at`도 함께 바꿔야 변경분에 나온다. 재료·속성 사전을 발행하거나 내릴 때와 재료 이름·사용 여부를 바꿀 때도 같다. 자동으로 바꾸는 트리거는 없다. 재료사전 적재([WBS 2.4.11](WBS_2.4.11_재료사전적재.md))는 응답의 재료가 달라진 상품만 바꾼다.

## API-CAT-I06 · POST /internal/v1/products/display-batch

```json
{ "productIds": ["1000030908", "demo-missing"] }
```

```json
{
  "success": true,
  "data": {
    "items": [
      {
        "productId": "1000030908", "productVersion": "3", "name": "유기농 고구마 1kg",
        "imageUrl": "https://images.example.com/1000030908.jpg", "imageVersion": "이미지 주소 목록의 SHA-256",
        "price": { "amount": 5990, "currency": "KRW" }, "saleStatus": "ON_SALE", "observedAt": "2026-12-15T01:00:00Z"
      }
    ],
    "missingProductIds": ["demo-missing"]
  },
  "error": null
}
```

- `productVersion`은 `product.source_revision`이다.
- 없거나 삭제된 상품, 이름·이미지·판매가·판매 상태 중 하나라도 확인되지 않은 상품은 `missingProductIds`에 담는다. 삭제나 소진을 뜻하지 않는다.
- `observedAt`은 `source_crawled_at`이고, 없으면 `updated_at`이다. 지금 적재 SQL은 `source_crawled_at`을 채우지 않는다.
- 1~200개를 받고 중복은 처음 나온 순서로 한 번만 준다. 200개를 넘으면 400 TOO_MANY_IDS, DB 조회가 실패하면 503 DISPLAY_NOT_READY다.

## imageVersion (API-CAT-I01·I02·I03·I06 공통)

대표 이미지와 GALLERY를 순서대로 합친 주소 목록의 SHA-256이다. 주소나 순서가 바뀌면 값이 바뀌고 이미지가 없으면 null이다. 이전에는 I01과 I02가 항상 null을 줬다. 주소를 그대로 두고 사진 파일만 바꾸면 값이 같으므로 사진을 교체할 때는 새 주소를 쓴다.

## 확인

`./gradlew :catalog-service:test --tests "*ProductCopyDisplayPostgresTest"` (Docker 필요)
