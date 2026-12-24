# WBS 2.3.8 상품 리뷰 조회

공유 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103)의 API-CAT-002를 따른다.

`GET /api/v1/products/{productId}/reviews?size=10&cursor=...`

```json
{
  "success": true,
  "data": {
    "rating": 4.9,
    "reviewCount": 544,
    "items": [
      { "reviewId": "r1", "rating": 5, "content": "고소해요", "authorDisplay": "김*준", "reviewDate": "2026.12.01", "sourceName": "원천 이름" }
    ],
    "nextCursor": null,
    "hasNext": false
  },
  "error": null
}
```

- `rating`과 `reviewCount`는 원천이 준 상품 전체 값이다. `items`의 개수나 평균으로 바꾸지 않는다. 모르면 null이다.
- `items`는 `product_review`에 저장한 리뷰다. dataset v2.0.2에는 리뷰 본문이 없어서 지금은 항상 빈 목록이다.
- 화면은 `reviewCount`가 0이고 `items`도 비었을 때만 "아직 리뷰가 없어요"를 보여 준다. `reviewCount`가 544인데 `items`가 비었으면 본문을 받지 못한 것이다.
- 원천 날짜는 형식이 정해져 있지 않아 정렬에 쓰지 않고 `reviewId` 순서로 보여 준다.
- `size`는 1~100이다. 범위를 벗어나거나 `cursor`가 잘못되면 400 VALIDATION_ERROR, 상품이 없거나 삭제됐으면 404 PRODUCT_NOT_FOUND다.
- 공개해도 되는 리뷰인지 표시하는 열이 없다. 리뷰를 적재할 때 공개할 수 있는 리뷰만 넣고, 공개할 수 없는 작성자 표시는 null로 넣어야 한다. `source_name`은 NOT NULL이라 숨겨야 하는 출처가 생기면 스키마도 바꿔야 한다.
