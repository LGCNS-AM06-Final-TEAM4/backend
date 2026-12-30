# 조합·간식·음료와 상품별 LLM 추천 이유

`combination-lab/catalog.py::recommend_sides`의 실제 상품 기반 곁들임 선정 방식을 현재
서비스 경계에 맞게 옮겼다. 원본은 상품 DB를 직접 읽고 규칙으로 이유를 작성한다.
이번 구현은 후보 선정 규칙을 유지하면서 **선정한 모든 상품의 이유를 OpenAI에 한 번에
요청하고 저장**한다. 원본의 SQLite 문서 저장소, 비공개 데이터셋, UI 서버는 복사하지 않는다.

## 실행 흐름

1. 생성 worker가 확정된 상황·선호, 실제 선택된 레시피 이름, 계산 완료된 메인 재료 조합,
   검증된 간식·음료 상품 후보를 전달한다. 메인 레시피나 재료를 LLM이 다시 작성하지 않는다.
2. 품절·가격 미확인·알레르기 미검증/충돌·제외/비선호 상품을 후보에서 제거한다.
   식품 부서와 카테고리, 어린이 등 상황의 카페인 조건, 원두·옵션 상품 등 원본 필터도 적용한다.
3. 메뉴 궁합(도시락·매콤함·구이 등), 휴대성, API-PREF-I01의 찜 상품 ID·양수 속성 가중치,
   기대 곁들임으로 후보를 평가한다. 점수 동률은 판매가와 문자열 상품 ID 순이다.
   내부 생성 훅은 요청 개수를 엄격히 확인하고, 공개 생성 worker는 부족한 곁들임만 생략한다.
4. 선택된 간식들, 그 뒤 음료들의 상품·궁합 근거·일치 선호를 **한 번의 Structured Outputs
   요청**에 담아 `gpt-5.4-mini`로 상품마다 구체적인 한국어 추천 이유를 생성한다.
   선호가 없으면 취향을 지어내지 않고 레시피·상황 궁합을 설명하도록 한다.
5. 이유와 상품·단계 구성을 함께 저장한다. LLM이 없는 상품을 만들거나 같은 상품을 두 번 답하거나,
   응답이 거절·미완료되면 그 응답을 쓰지 않는다. 내부 생성 API는 502로 실패하고, 공개 생성 작업은
   메인 조합을 살리기 위해 로컬 문구(`provider=MOCK`)로 저장한다.
   일부 상품의 이유가 빠지거나 비었거나, 없는 선호를 근거로 답하거나, 근거에 없는 구매·찜·취향·
   건강 효과를 말하면 그 상품의 문구만 같은 검증 근거의 로컬 문구로 대체한다.
   이때 AI를 재호출하지 않는다. 규칙은 [personalized-side-reasons.md](personalized-side-reasons.md)에 있다.
6. FE는 상세 응답 하나로 메인 재료 + 모든 간식·음료 + 상품별 이유 + 전체 단계 금액을 받는다.
   슬라이더 최소값은 메인만 포함한다. 간식 한 줄씩, 그 뒤 음료 한 줄씩 추가한다.
   화면에서 단계와 이유를 로컬로 바꿀 수 있고, 저장할 때 기존 CMB-012 PATCH를 사용한다.
   상세 조회·이름 변경·단계 변경에는 LLM 호출이 없다.

기본은 간식 1개와 음료 1개다. `profile.snackCount`와 `drinkCount`를 각각 0~5로 지정한다.
식품 후보는 Catalog/생성 worker가 공급해야 하며, 비공개 상품 파일이나 다른 서비스 DB를
이 서비스에서 읽지 않는다. 포장 수량은 후보의 검증된 `quantity`를 사용하며 인분으로 추측하지 않는다.

## 현재 연결점

- 내부 API: `POST /internal/v1/combinations`, 필수 헤더 `X-Internal-Key`.
  Gateway에서는 `/internal/**`에 접근할 수 없으므로 FE가 이 API로 임의 상품을 주입할 수 없다.
- worker 직접 연결: `await generate_completed_combination(db, request, settings)`.
  직접 호출은 flush만 한다. #129 worker가 결과·상태·outbox와 함께 commit/rollback해야 한다.
- 내부 API는 생성 후 Catalog 현재 상품을 재조회하고 상세를 조립한 다음 commit한다.
- 공개 FE 조회: `GET /api/v1/combinations/{combinationId}`.
- 공개 저장: `PATCH /api/v1/combinations/{combinationId}`.

3.9.2에서 공개 CMB-010의 실제 DB polling worker에도 연결했다. `SideSource`가 PREF-I01을 읽고,
같은 추천 발행판의 CAT-I05 후보와 CAT-I01 현재 표시·가격·속성 정보를 결합한다. 설명은 DB
완료 트랜잭션 전에 한 번에 생성하며 결과·상태·조합 상세·DRAFT outbox는 함께 커밋한다.
입력 계약과 실행 가능한 가상 예시는 `tests/fixtures/combination/generation_input.json`이다.
worker가 넘긴 상품 분류·알레르기 판정·원재료명은 신뢰된 내부 입력이어야 한다.
LLM 설명은 알레르기 검증을 대신하지 않는다.

`request.context.combinationId`에는 #129의 resultId를 그대로 쓴다. 최초 context.items에는
포함 상태 MAIN만 전달한다. `request.calculation`은 그 MAIN의 SUCCEEDED 계산 결과다.
`profile.recipeNames`는 그 결과의 실제 레시피명이다. `sideCandidates`는 같은 상품 ID를
중복하지 않는다. LLM은 가격이나 수량을 변경할 수 없고, 기존 계산기에 맞춰 선정된 곁들임의
검증된 가격·포장 수량을 결과에 합친다.

## FE 응답에서 사용할 필드

```json
{
  "sliderLevel": 0,
  "totalAmount": 7500,
  "sideRecommendations": [
    {
      "itemId": "side-0003001",
      "kind": "SNACK",
      "addedAtLevel": 1,
      "basis": "PREFERENCE",
      "matchedPreferences": ["바삭"],
      "reasonMessage": "가상 바삭 크래커, 가상 주먹밥에 곁들여 보세요. 바삭한 걸 좋아하시는 회원님께 맞는 상품이에요.",
      "item": {"productId": "0003001", "name": "가상 바삭 크래커", "quantity": 1, "amount": 500}
    }
  ],
  "recommendationGeneration": {
    "provider": "OPENAI",
    "model": "gpt-5.4-mini",
    "promptVersion": "preference-side-reasons-v4",
    "preferenceEpoch": "1",
    "preferenceRevision": "12",
    "catalogVersion": "추천 발행판 ID",
    "dictionaryVersion": "사전 판 ID"
  }
}
```

가상 값으로 주요 필드만 발췌했다. 실제 `item`은 기존 CombinationItem 전체 필드를 포함한다.
`sideRecommendations`에는 **현재 제외된 간식·음료까지 전부** 담는다. 따라서 현재 단계가 0이어도
FE가 별도로 상품/이유를 요청할 필요가 없다. `sliderLevels[].includedItemIds`와 `totalAmount`로
화면을 조립하며, 새로 추가된 상품의 이유는 `sideRecommendations[].addedAtLevel`로 찾는다.
각 단계의 `reasonMessage`에도 그 단계에서 추가되는 상품의 저장된 이유를 넣는다.
메인만 있는 `sliderLevels[0].reasonMessage`는 `null`이다. 단계 0에서는 말풍선을 숨기고,
단계 n에서는 `sliderLevels[n].reasonMessage`를 표시한다. CMB-012 응답 형식은 그대로이며
FE는 최초 상세 응답의 단계별 문구를 재사용한다.

`mainItems`/`sideItems`/`excludedItems`는 현재 선택 단계를 나타내는 기존 계약을 유지한다.
조회 시 판매가·품절 변화는 금액에 반영되지만 상품, 추가 순서, LLM 이유는 재생성하지 않는다.
`provider=MOCK`는 고정 개발용 문구이며 실제 모델 출력으로 표시하면 안 된다.
곁들임을 요청하지 않은 경우에는 `recommendationGeneration=null`이며 LLM을 호출하지 않는다.

## 환경 설정

단독 Python 실행은 `combination-service/.env.example`을 `.env`로 복사한 뒤 다음 값을 채운다.
기존 `.env`가 있으면 필요한 키만 추가하고 기존 값은 보존한다.

```dotenv
LLM_MODE=live
PREFERENCE_SERVICE_URL=http://localhost:8084
OPENAI_API_KEY=replace-with-your-own-key
OPENAI_MODEL=gpt-5.4-mini
OPENAI_RECOMMENDATION_MODEL=gpt-5.4-mini
OPENAI_TIMEOUT_SECONDS=60
OPENAI_MAX_OUTPUT_TOKENS=4000
INTERNAL_API_KEY=replace-with-the-shared-internal-key
```

실제 API 키와 내부 공유 키는 사용자가 설정한다. replace-with 값은 실호출/내부 접근에 사용할
수 없다. DB_PASSWORD와 Catalog 주소도 실행 환경에 맞게 설정한다.
Compose 실행은 `infra/local/.env`에서 같은 OpenAI 키를 설정한다. `infra/local/stack.yml`이
모델·시간 제한·출력 제한을 컨테이너로 전달한다. Compose의 기본 모드는 계속 mock이며,
`infra/local/.env`에서 `LLM_MODE=live`로 바꿔야 실제 모델을 사용한다.

`OPENAI_RECOMMENDATION_MODEL`이 없거나 빈 값이면 `OPENAI_MODEL`을 따른다.
서비스용 예시는 두 값을 모두 요청한 `gpt-5.4-mini`로 지정한다.
기존 extract/concept 모델 설정은 별도로 유지한다. 참고 코드의 `LLM_API_KEY`/`LLM_MODEL`은
현재 서비스에서 쓰지 않으며 `OPENAI_*` 설정을 사용한다.

## 재시도·실패·마이그레이션

한 번의 생성은 SDK 자동 재시도를 끄고 한 번의 요청만 보낸다. 같은 combinationId와 같은
생성 입력으로 재전송하면 기존 결과를 사용한다. 동시에 들어오는 같은 요청도 DB 예약 행으로
직렬화해 중복 LLM 호출을 막는다. 다른 입력/모델/모드로 같은 ID를 쓰면
409 `COMBINATION_GENERATION_CONFLICT`다. DB 예약 대기는 별도 스레드에서 처리해 다른
요청의 LLM 응답 처리를 막지 않는다.

내부 생성 API는 실패하면 예약과 결과를 함께 rollback한다. 실패한 생성 요청은 다시 시도할 수 있으며,
그때는 새로운 최초 생성 호출이 발생한다. 이미 저장된 결과의 조회·편집에는 호출이 없다.
LLM 오류는 502 `RECOMMENDATION_GENERATION_FAILED`, 필요한 후보 부족은
409 `SIDE_CANDIDATES_INSUFFICIENT`, 후보 중복은 400 `SIDE_CANDIDATE_DUPLICATE`다.
잘못된 내부 공유 키는 401이다. API 키·프롬프트·API 오류 본문은 오류 응답에 노출하지 않는다.

배포 전 combination 스키마에 V1 상세 테이블과
`migrations/005_combination_generation_command.sql`을 적용한다.
Python 서비스가 이 SQL을 자동 실행하지는 않는다. 가상 프리뷰만 별도 메모리 DB를 만든다.

## 직접 확인

`combination-service` 폴더에서:

```powershell
# 네트워크 없는 가상 데이터 프리뷰
.venv/Scripts/python.exe scripts/preview_side_recommendations.py --mode mock

# .env에 실제 키를 설정한 뒤, 같은 가상 데이터로 실제 OpenAI 호출 (사용량 발생)
.venv/Scripts/python.exe scripts/preview_side_recommendations.py --mode live

.venv/Scripts/python.exe -m pytest tests/test_combination_generation.py -v
.venv/Scripts/python.exe -m pytest -v
```

프리뷰는 운영 DB·Catalog·Order에 접근하지 않는다. live 프리뷰는 OpenAI에만 실제 요청한다.
SDK/스키마 구현은 [OpenAI Structured Outputs 문서](https://developers.openai.com/api/docs/guides/structured-outputs)를
따르며 응답 거절·미완료와 ID/취향 근거 같은 업무 규칙은 애플리케이션에서 추가 검증한다.

실제 키로 OpenAI 호출, PostgreSQL 마이그레이션 및 실제 상품 데이터 통합은
이번 자동 테스트에서 실행하지 않는다. 테스트는 OpenAI SDK의 실제 직렬화·응답 파싱 경로를
httpx.MockTransport로 검증한다. 실호출 성공을 확인한 것으로 기록하지 않는다.

2026-12-24 당시 검증: Python 3.11 전체 pytest 267개·subtest 138건 통과,
비공개 Catalog ZIP 미제공으로 1개 건너뜀. 신규 생성 검증 20개에는 실제 SDK를 사용하는
일괄 요청, 여러 간식의 단계별 추가, 재조회/편집 시 호출 없음, 동시 재시도의 단일 호출,
실패 후 rollback·재시도, 상품/선호 조작 응답 거절이 포함된다.
Node 테스트 7개·변경 Python 파일 Ruff 검사·mock 프리뷰도 통과했다.

3.9.2의 연결·안전·커뮤니티 경계와 검증 범위는
[취향 근거와 곁들임 말풍선](personalized-side-reasons.md)을 따른다.
