# 3.9.2 취향 근거와 곁들임 말풍선

관련 이슈: [#371](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/371)

## 명세와 실행 경로

- [기능 명세 FN-CMB-045](https://docs.google.com/spreadsheets/d/1NnMHK8fKuFDfDilm1pOwC8a-4apPzkCSWwj5go7sXcU/edit?gid=2120534804): 단계별 상품과 이유를 미리 준비하며 슬라이더에서 AI를 호출하지 않는다.
- [API-CMB-012](https://app.notion.com/p/21a710ba68e383c0b7d681445b5e2def): PATCH는 단계·이름만 변경하고 AI를 호출하지 않는다. 응답 계약을 바꾸지 않았다.
- [API-PREF-I01](https://app.notion.com/p/1da710ba68e3820d9375015348aa5d8f): Notion의 응답·오류 상세는 비어 있다. 구현된 `CombinationContextController`, `CombinationContext`, 생산자 JSON Schema의 실제 v1.0 계약을 기준으로 연결했다.

`POST /api/v1/combinations` → DB 작업 큐 → 취향 조회 → 메인 계산(보유 조미료 제외) → `SideSource.prepare` →
추천 발행판/현재 상품 조회 → 후보 선정 → 설명 한 번에 생성 → 결과·상세·DRAFT outbox 커밋.
조회·이름 변경·슬라이더 저장은 저장된 이유를 사용한다. 기본 간식 1개·음료 1개를 제공하며,
적합한 후보가 없는 종류는 생략한다. 새 상품을 만들거나 미검증 상품으로 채우지 않는다.

## 근거 대조

| 입력 | 대조 | 설명에 허용되는 근거 |
| --- | --- | --- |
| `wishlist.items[].productId` | 선정 상품 ID와 정확히 일치 | 찜해 둔 상품. 구매·주문 사실로 표현 금지 |
| `generalPreference.attributeWeights` | 개인화 잠금 해제 상태에서 양수 가중치 속성 ID가 상품의 실제 속성 ID와 일치 | 해당 속성 선호 |
| 용량·수량·보관 속성(`volume`·`count`·`storage`) | 가중치가 있어도 근거와 곁들임 점수에서 제외 | 없음 |
| 개인화 잠금·빈 활동·미일치 | 행동 선호 근거를 만들지 않음 | 레시피·상황·휴대성 등 메뉴 궁합 |
| 음수 속성 가중치 | 후보 점수를 낮춤 | 긍정적 선호라고 설명하지 않음 |
| 알레르기·확정/대기 제외 | 상품/재료/알레르기 ID로 후보에서 제외 | 설명 프롬프트에 보내지 않음 |

PREF-I01은 공통 envelope 없는 JSON과 `Preference-Profile-Version` 헤더를 반환한다.
`X-Internal-Key`만 전송하고 외부 입력의 사용자 헤더를 전달하지 않는다. 사용자 ID·스키마·
정책·가중치·준비 상태를 검사한다. 안전 정보 또는 취향 컨텍스트를 확인할 수 없으면
`503 PREFERENCE_CONTEXT_UNAVAILABLE`로 처리한다.

비동기 작업에서 곁들임은 부가 정보다. 취향·Catalog 조회 실패, 시간 초과, 예상 밖 오류가 나면 원인을
로그에 남기고 곁들임 없이 메인 조합을 저장한다(`SUCCEEDED`, 단계 0만 있음). OpenAI만 실패하면 이미
검증한 상품을 로컬 문구와 함께 저장하고 `recommendationGeneration.provider`는 `MOCK`(모델 출력이 아님)이다.
preference의 `preference.home.approved-dictionary`가 비어 있으면 취향 조회가 항상 실패해 곁들임이 나오지 않는다.

취향 조회와 Catalog 조회는 타임아웃·연결 오류·5xx일 때 한 번만 다시 시도한다.

사전은 두 가지이고 버전이 서로 다르다. 속성·재료는 PREF-I01 `versions.dictionaryVersion`을 CAT-I05
manifest의 `dictionaryVersion`과 비교하고, 알레르기는 `safety.allergens[].dictionaryVersion`을 CAT-I05
상품의 `safetyMetadataVersion`과 비교한다. 알레르기 버전이 다르거나 없으면 코드를 비교할 수 없으므로
알레르기가 있는 사용자에게는 그 상품을 제외한다.

문장에서 뺀 음식("비건", "우유 빼고")은 작업의 `avoid`(`allergenCodes`·`terms`·`nameCodes`)를 모두 넘겨
메인과 같은 `product_has`로 거른다. 간식·음료는 상품 라벨도 `nameCodes`와 비교한다. "초코 과자"처럼
이름에 우유가 드러나지 않는 상품이 많고, 곁들임은 없어도 되므로 의심되면 뺀다.

CAT-I05의 사전·발행판을 PREF-I01과 맞춘다. `recommendable=true`, 판매 중,
안전·재료 `COMPLETE`인 간식/음료 부문만 사용한다. 불변 발행판은 worker에서 버전별로 캐시하고,
최대 100페이지를 전부 읽는다. 찜·행동 점수·상품 ID 순의 최대 200개를 CAT-I01로 다시 읽어
가격·품절·원본 revision·속성 사전을 확인한다. 버전이 바뀐 상품은 건너뛴다.
전체 홈 추천 알고리즘을 재현하는 작업은 아니며 온보딩·가격 비선호·모달 점수는 이 설명의
근거로 주장하지 않는다. 원래 궁합 점수에 찜 8점, 속성 평균 가중치 × 8점을 더하고,
동점이면 가격·상품 ID 순으로 선정한다.

LLM에는 선정된 상품 이름·종류·카테고리와 일치한 선호 **라벨**, 궁합 근거만 보낸다.
사용자 ID, 원본 활동 이력, 안전 조건은 보내지 않는다.

받은 문구는 **허용한 말로만 이루어졌을 때** 쓴다. 금지어 목록은 표현을 조금만 바꿔도 빠져나가므로
("우유를 사용하지 않은", "사 보신", "하트를 눌러 두신") 모르는 단어가 하나라도 있으면 대체한다.

| 문장에 쓸 수 있는 말 | 조건 |
|---|---|
| 상품명 전체, 레시피의 요리 이름 | 상품명은 필수. 레시피의 특징("비건", "달콤")으로 상품을 꾸밀 수 없다 |
| 분류와 `pairingEvidence`에 있는 말 | 검증된 궁합 근거. "기름진 메뉴"처럼 요리를 설명하는 말은 통째로만. 분류만으로는 이유가 되지 않는다 |
| 소풍·저녁·집들이처럼 정해 둔 상황 단어 | 상황에 실제로 있을 때만. 사용자가 쓴 다른 말은 쓰지 않는다 |
| 어울려요·곁들이기·함께·좋은 등 정해 둔 연결 표현 | 사실을 주장하지 않는 말만 등록 |
| "찜해 두신 (상품명)", "찜해 두신 상품" | "찜한 상품" 근거가 있을 때. 있으면 필수 |
| "달콤한 걸 좋아하시는 회원님께", "좋아하시는 바삭한 식감" | 일치한 취향 속성에만. 하나 이상 필수 |

취향 근거가 없으면 "어울려요", "곁들이기 좋은"처럼 둘의 관계를 말해야 한다. "주먹밥, 버터 쿠키"처럼 이름만 나열하면 대체한다.
로그에는 원인의 종류만 남긴다. 모델이 사용자가 쓴 말을 따라 쓸 수 있으므로 단어 자체는 기록하지 않는다.

정해 둔 표현을 늘릴 때는 부정("없는"), 과거 행동("고르신"), 상품의 사실("신선한")을 넣지 않는다.
허용 범위를 좁게 잡아 자연스러운 문장도 대체될 수 있다. 이때도 근거가 같은 로컬 문구가 나간다.
그 상품만 같은 근거의 로컬 문구로 대체하고 원인을 로그에 남긴다. 단어 검사이므로 의미 전체를
증명하는 장치는 아니다.

로컬 문구는 "달콤한 걸 좋아하시는 회원님께 맞는 상품이에요"처럼 쓴다. 문구는 생성할 때 저장되고
닉네임은 나중에 바뀔 수 있으며 이 서비스가 갖고 있지도 않으므로, 이름 대신 "회원님"으로 부른다.

선정하지 않은 상품·중복 답·API 오류·거절·미완료·구조 오류는
`RECOMMENDATION_GENERATION_FAILED`이다. 작업에서는 위와 같이 로컬 문구로 저장하고, 내부 생성 API는 502를 반환한다.

작업의 live 호출은 실패해도 `ai_call_log`에 모델·토큰·지연·상태를 남긴다. 비용은 추천 모델이 조건 추출
모델과 같을 때만 `EXTRACT_*_USD_PER_MILLION`으로 계산하고, 다르면 비워 둔다. 내부 생성 API는 기록하지 않는다.

`recommendationGeneration`의 optional `preferenceEpoch`, `preferenceRevision`, `catalogVersion`,
`dictionaryVersion`으로 생성 시점의 근거 판을 추적한다. 문자열 버전·ID를 숫자로 변환하지 않는다.
예전 저장 조합의 이유는 소급 재생성하지 않는다.

## 화면과 커뮤니티

최초 CMB-011의 `sliderLevels`와 `sideRecommendations`를 저장한다. 단계 0의 `reasonMessage`는
`null`이며 말풍선을 숨긴다. 단계 n에서는 해당 `sliderLevels[n].reasonMessage` 또는
`sideRecommendations[].addedAtLevel == n`의 상품 이유를 보여준다. PATCH 결과는 기존 형식이다.

타인 피드 구매 경로는 실제로 있다. `CartService.addCombination`은 `sourceType=FEED`를
`community.getFeedComposition`으로 읽는다. AI 조합은 CMB-I01로 따로 읽는다.
FEED 구매·저장 데이터에는 개인화 이유가 없으며 조합 생성 worker를 호출하지 않는다.
CMB-011/012는 소유자를 확인하여 타인 조합을 `403 FORBIDDEN`으로 차단한다.
CMB-I01 스냅샷도 상품·수량·역할만 내보내므로 원 작성자의 말풍선을 다른 사람에게 복사하지 않는다.
커뮤니티·주문 서비스 구현과 외부 API 경로는 변경하지 않았다.

## 설정과 검증

`PREFERENCE_SERVICE_URL`을 설정하면 worker와 내부 생성 훅에서 취향 API를 사용한다.
Compose는 `GENERATION_DATA_DIR`(실제 데이터)을 적었을 때 `http://preference-service:8084`를 넣는다.
샘플 모드는 비워 두므로 `combination` 프로필만 띄워도 preference·catalog 없이 조합이 만들어진다.
샘플 모드에서도 시험하려면 `all` 프로필과 `PREFERENCE_SERVICE_URL`을 함께 쓴다.
빈 값이면 간식·음료 추천이 없으며 worker가 시작할 때 경고를 남긴다. 실제 서비스에서는 반드시 설정한다.
`LLM_MODE=mock`은 실제 LLM 호출 없이 연결을 검증하고, `live`는 기존 OpenAI 설정을 사용한다.
AWS 환경변수와 combination → preference 포트 접근을 Terraform에 추가했으며, 적용·배포는 별도다.

검증 파일:

- `test_preference_context.py`: 생산자 계약·헤더·신원·잘못된 가중치·버전·안전 제외·알레르기 사전 버전·한 번 재시도.
- `test_personalized_sides.py`: 실제 속성 근거, 잠금 상태, 문구 대체, Catalog 페이지/캐시/revision,
  worker 저장·슬라이더 왕복 중 외부 호출 1회, 스냅샷에서 개인화 문구 미노출, 실패 시 원자성, 근거 종류별 허용 표현과 로컬 문구.
- 기존 `test_combination_generation.py`: SDK 요청 경계, 일괄 생성, 멱등 재시도와 슬라이더 무재호출.
- 기존 `test_combination_items.py`: 상품 교체 후 이전 상품의 설명 제거와 메인 단계 문구 숨김.

실 서비스 PREF/Catalog/OpenAI, AWS 배포와 PostgreSQL 동시성 검증은 이 로컬 테스트와 구분한다.

2026-12-30 PR 리뷰 반영 후 로컬 검증(Python 3.11.9): 전체 pytest **2,019 통과·43 건너뜀**, subtest 138 통과.
같은 날 3.4.3 연동(보유 조미료, 매운 것 제외) 후: 전체 pytest **2,098 통과·47 건너뜀**, subtest 138 통과. PostgreSQL 테스트는 건너뛴 쪽에 있다.
`docker compose config -q`가 `combination`·`preference`·`all` 프로필에서 통과했다. 아래 나머지는 2026-12-29 확인 결과다.
변경 Python 파일 Ruff 검사, Node 출력 발행 테스트 7개, 외부 호출 없는 mock 프리뷰가 통과했다.
`terraform fmt -check -recursive infra/aws` 및 base의 `terraform validate`도 통과했다.
Windows provider는 공식 서명·플랫폼 체크섬을 검증했으며 저장소 잠금 파일은 원래대로 보존했다.
기존 Cloud Map `failure_threshold`의 deprecated 경고 1건이 있다. Terraform apply는 실행하지 않았다.
