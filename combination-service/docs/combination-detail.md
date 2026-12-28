# 2.5.8 CMB-011 상세 응답 조립 (#144)

이 문서는 #144의 순수 조립기 범위를 기록한다. #198의 HTTP·저장·현재가 기반 슬라이더
연결은 [combination-detail-api.md](combination-detail-api.md)를 따른다.

선행 #128 계산기의 완료된 구성과 조회 시점 상품 스냅샷으로 CMB-011 응답 본문을 조립한다.
HTTP 라우트, DB, 인증, Order 호출, #129 작업 실행 코드를 추가하거나 수정하지 않는다.
레시피 추천·간식 추가·상품 순위·구매 수량 재계산도 하지 않는다.

## 입력 경계

`app/services/combination_detail.py`의 `assemble_combination_detail(calculation, context, current_products)`는
순수 함수다. `parse_detail_inputs`는 context/products 사전 입력을 엄격한 Pydantic 모델로 검증한다.
숫자 상품 ID, 문자열 불리언, 실수 수량, 음수 가격을 자동 보정하지 않는다.

| 입력 | 공급 책임 |
| --- | --- |
| calculation | #128의 SUCCEEDED 결과. unresolved가 없고 항목 수·생성 시점 금액이 일치해야 한다. |
| context | 저장된 combinationId·제목·이미지·version·draftSavedAt·saved·슬라이더 스냅샷 |
| context.items | 각 상품에 대응하는 고정 itemId, skuId, MAIN/SIDE 역할, excluded 여부 |
| context.pantryLabels | 계산 결과에서 제외된 lineId의 표시용 재료명. ID를 재료명처럼 노출하지 않는다. |
| current_products | 조회 시점의 상품/SKU별 이름·이미지·정가·판매가·판매 상태와 외부에서 판정한 warnings |

itemId, saved, 역할, 조합 버전, 임시저장 시각을 조립 함수가 임의로 생성하지 않는다.
조회할 때마다 새 itemId를 발급하지 않는다. 상품 ID는 앞자리 0을 포함한 문자열로 유지한다.
skuId도 정확히 일치해야 하며 SKU 상품에 기본 상품 가격을 대신 적용하지 않는다.
현재 상품이 없거나 중복되면 오래된 계산 가격으로 대체하지 않는다.

`CurrentProduct`는 **내부 조립 입력**이며 CAT-I02에 새로운 wire 필드를 추가한 것이 아니다.
후속 어댑터가 상품 조회와 경고 판정 결과를 이 입력에 맞춰 제공해야 한다.
saved는 Order 기준 상태 또는 명세상 마지막 저장 요청 상태를 호출 측에서 제공한다.
이 함수는 Order 저장 여부를 조회하거나 false로 추정하지 않는다.

## 상세 응답 매핑과 금액

- `MAIN`은 mainItems, `SIDE`는 sideItems로 보낸다. excluded=true이면 역할과 무관하게 excludedItems로 보낸다.
- quantity는 #128의 **구매 포장 수**를 유지한다. 필요 재료량 600g을 quantity=600으로 넣지 않는다.
- amount = 조회 시점 discountPrice × quantity다. 정가 price와 생성 시점 unitPrice는 대체 판매가가 아니다.
- totalAmount는 **포함 상태이면서 품절이 아닌 항목**의 amount 합계다.
- itemCount는 포함 항목의 줄 수(품절 포함), soldOutCount는 그중 품절인 줄 수다. 구매 포장 수 합계가 아니다.
- 품절 상품도 가격·수량·amount와 soldOut=true를 표시한다. 합계에서만 제외한다.
- 제외 상품은 별도 목록에서 표시하며 itemCount·soldOutCount·totalAmount에 포함하지 않는다.
- 상품과 수량을 재선정하지 않는다. 가격 변경으로 더 저렴한 후보가 생겨도 기존 구성을 유지한다.
- pantryExcludedIngredients는 계산에서 제외한 재료의 표시명 목록이다. 구매 상품으로 되살리지 않는다.

슬라이더의 구성·단계별 금액·문구는 명세대로 **저장된 사전 계산 스냅샷**을 보존한다.
현재 선택 단계와 itemId 참조/제외 상태의 일관성을 검증하되 단계 생성이나 슬라이더 편집은 하지 않는다.
따라서 가격이 바뀌면 현재 totalAmount와 과거 sliderLevels[].totalAmount가 다를 수 있다.
슬라이더 금액까지 현재가로 갱신할지 여부는 이 범위에서 임의로 변경하지 않는다.

## 미해결과 검수 정보

| 상황 | 처리 |
| --- | --- |
| PARTIAL/FAILED/미해결 결과 | CALCULATION_NOT_COMPLETE, 완료 상세 응답을 만들지 않음 |
| 빈 SUCCEEDED | CALCULATION_EMPTY, 빈 구성 완료로 표시하지 않음 |
| 생성 결과의 항목/건수/금액 불일치 | CALCULATION_INVALID |
| 조회 시점 판매가 null | CURRENT_PRICE_UNKNOWN. 0원·정가·생성 시점 가격으로 대체하지 않음 |
| 명시적인 현재 판매가 0 | 알려진 0원으로 계산. null과 구분 |
| 판매 상태 미확인·불일치 | CURRENT_SALE_STATUS_UNKNOWN / CURRENT_SALE_STATUS_CONFLICT |
| 현재 상품 누락·중복 | CURRENT_PRODUCT_MISSING / CURRENT_PRODUCT_DUPLICATE |
| 역할·항목·슬라이더 참조 불일치 | ITEM_ASSIGNMENT_MISMATCH / SLIDER_SNAPSHOT_INVALID |
| 보유 재료의 표시명 누락 | PANTRY_LABEL_MISSING |

가격 미확인은 품절/제외 항목이라도 현재 구현에서는 명확한 오류로 남긴다.
불완전한 가격을 포함한 공개 응답의 nullable 계약을 이 이슈에서 임의로 확정하지 않는다.
후속 HTTP 어댑터가 위 내부 오류를 공개 상태·오류 계약에 연결해야 한다.

외부 경고 `ALLERGY`, `CANNOT_EAT`는 보존하고 중복만 제거한다.
현재 상품의 allergyChecked=false이면 `DetailAssembly.review_issues`에 ALLERGY_NOT_VERIFIED를 남긴다.
이는 응답의 warnings에 ALLERGY를 임의로 추가하거나, 경고가 비었으므로 안전하다고 판단하는 처리가 아니다.
미검증 상품의 ALLERGY 경고 표시 정책(DB-19)은 아직 결정하지 않았다.
`review_issues`는 **내부 검수 정보**이며 CMB-011 응답에 새 필드를 추가한 것이 아니다.
후속 HTTP 연결 시 이 정보를 버리지 말고 미검증 표시 정책을 먼저 정해야 한다.
가격 오류와 알레르기 미검증은 서로 별개다. 금액 조립 성공은 알레르기 안전성 승인이 아니다.

## 가상 샘플과 눈으로 확인하기

#128의 sample.json/expected.json은 수정하지 않는다. detail_context.json에는 가상 표시 정보만 추가했다.
실제 비공개 상품명·이미지·가격 데이터셋을 복사하거나 읽지 않는다.
메인/사이드 매핑 테스트는 입력 역할의 분리만 검증하며 닭고기를 간식으로 추천하는 정책을 만든 것이 아니다.

프로젝트 루트에서 실행:

```powershell
py -3.11 combination-service/scripts/preview_combination_detail.py --case unchanged
py -3.11 combination-service/scripts/preview_combination_detail.py --case price-change
py -3.11 combination-service/scripts/preview_combination_detail.py --case sold-out
py -3.11 combination-service/scripts/preview_combination_detail.py --case excluded
py -3.11 combination-service/scripts/preview_combination_detail.py --case unknown-price
py -3.11 combination-service/scripts/preview_combination_detail.py --case allergy-unverified
```

| 사례 | 결과 |
| --- | --- |
| unchanged | 1,000원 × 3 + 4,500원 × 1 = 7,500원 |
| price-change | 쌀 현재 판매가 1,200원 → 총액 8,100원, 상품·구매 수량은 그대로 |
| sold-out | 쌀 품절 → 총액 4,500원, itemCount=2, soldOutCount=1 |
| excluded | 닭고기 제외 → 총액 3,000원, itemCount=1, 제외 목록 1줄 |
| unknown-price | CURRENT_PRICE_UNKNOWN, 종료 코드 2 |
| allergy-unverified | 총액 7,500원 + 별도 ALLERGY_NOT_VERIFIED 검수 정보 |

CLI는 공개 API 응답 본문을 response에, 내부 검수 정보를 reviewIssues에 표시한다.
모든 가상 상품은 실제 알레르기 검사를 수행하지 않았으므로 다른 사례에서도 검수 정보가 나온다.
API 서버나 DB를 켜지 않아도 실행할 수 있지만 브라우저 화면이나 실제 HTTP API가 추가된 것은 아니다.

```powershell
Push-Location combination-service
py -3.11 -m pytest tests/test_combination_detail.py -v
py -3.11 -m pytest -v
Pop-Location
```

PR 대상은 develop, 이슈 연결은 `Closes #144`다. #107/#129 브랜치 코드는 가져오지 않는다.

2026-12-23 검증: Python 3.11.18에서 전체 pytest 123개·하위 검증 138건 통과,
그중 상세 조립 신규 사례 39개 통과. Node 출력 복구 테스트 7개 및 변경 Python 파일 Ruff 검사 통과.
실제 HTTP·DB·Order 연동과 Docker 이미지 빌드는 이 이슈에서 실행하지 않았다.
