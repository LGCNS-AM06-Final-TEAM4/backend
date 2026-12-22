# 데이터 검증과 배포 확인

상품 원본·상품별 속성·리뷰·알레르기 근거는 저장소와 Docker 컨텍스트에 포함하지 않는다.
Dockerfile.dockerignore는 앱·테스트·도구 및 검토된 JSON 세 파일만 허용한다.
상위 combination-service·data·curated 디렉터리를 통째로 재포함하지 않는다.

## 실행

combination-service에서:

```sh
node --test tests/test_publish_output.mjs
python -m pytest -v
node scripts/export_final_recipe_schema.mjs <input.jsonl> <dedicated-output-directory>
```

내보내기는 빈 입력, 전부 제외된 입력, 잘못된 ID·인분·재료를 거부한다.
인분은 유한한 양수이며 재료는 한 개 이상 필요하다. 재료 key는 비공백 문자열,
quantity는 유한한 양수 또는 미확인을 뜻하는 null이다. 문자열 숫자와 boolean은 수량으로 받지 않는다.
단위는 원천 단위를 보존하며 중량·인분으로 자동 환산하지 않는다.
사전에 semantic_id가 없으면 오류이며 미등록 재료를 임의의 승인 ID로 만들지 않는다.

## 사전·정책 경로와 실행 환경

기본 경로는 Python의 __file__과 Node의 import.meta.url 기준이다. 다른 작업 디렉터리에서
실행해도 달라지지 않는다. 컨테이너의 Python 모듈은 /app/app/data_pipeline에 있으므로
parents[2]는 /app이고 기본 사전은 /app/data/curated/ingredient_synonyms.json이다.

- COMBINATION_DATA_ROOT: 사전·정책이 있는 디렉터리. Python 사전과 Node exporter가 공유한다.
- INGREDIENT_SYNONYMS_PATH: 개별 사전 파일 경로. 위 디렉터리보다 우선한다.
- 운영 설정에는 절대 경로를 사용하고, 경로 변경 후 프로세스를 재시작한다(사전은 캐시됨).
- 앱 기동 실패 시 실제 사전 경로·원인·설정 변수명을 포함한 RuntimeError를 원래 예외와 함께 남긴다.

Node exporter는 배포 전 오프라인 정제 도구이며 FastAPI 서비스에서 호출하지 않는다.
Node와 scripts는 개발 환경 및 Docker build 단계에만 제공한다. 최종 API 이미지에 Node나
Node 라이브러리를 추가할 필요가 없으며, 컨테이너 안에서 exporter를 실행하는 구성은 지원하지 않는다.

recipe_review_policy.json의 excluded_recipe_ids는 입력 검증 후, 레시피·재료 연결 생성 전에 적용한다.
manifest에 입력 건수·제외 건수·출력 건수·정책 버전을 기록한다.
모두 제외되면 기존 출력을 보존하고 실패한다. menu_type_overrides 등 다른 검수 정책은 이 도구에서
자동 적용하지 않는다. 이 도구의 역할은 최종 레시피 입력 검증·제외·내보내기다.

is_candidate는 원천 is_sold_out과 공유 API soldOut을 모두 받는다.
어느 하나라도 true면 제외하고 잘못된 타입은 오류로 처리한다.
recommendable과 project_candidate_eligible도 boolean 또는 null만 허용한다.
이는 입력 호환 처리이며 외부 API용 응답 직렬화나 전체 상품 적격성 검증을 구현한 것은 아니다.

## Docker 확인

저장소 루트에서 Docker Desktop/Engine을 실행한 뒤:

```sh
python combination-service/scripts/check_container.py
```

컨텍스트만 먼저 검사하려면:

```sh
python combination-service/scripts/check_build_context.py
```

검증 도구는 임시 폴더에 공개 허용 파일 9개와 가상 비공개 파일 20개를 만들고 실제 ignore 규칙을 적용한다.
FROM scratch / COPY .만 사용하는 Docker 빌드의 결과를 로컬로 내보내 정확히 허용 파일만 있는지 검사한다.
실제 저장소나 상품 원본을 테스트 컨텍스트로 보내지 않고, 이미지를 내려받거나 컨테이너를 실행하지 않는다.
성공하면 Docker context isolation OK와 허용·제외 파일 목록을 출력한다.
check_container.py도 이미지 빌드에 앞서 이 검사를 실행한다.

공용 Dockerfile로 빌드하면서 Node 테스트와 pytest를 실행하고,
최종 이미지로 컨테이너를 띄워 실제 lifespan 이후 health=UP을 확인한다.
포트를 외부로 열지 않고 실제 비밀번호·상품 원본·볼륨을 사용하지 않는다.
최종 이미지에는 기동 필수 재료 사전을 넣고 Node·scripts·테스트는 복사하지 않는다.
검증 컨테이너는 성공·실패 모두 정리하며 빌드 이미지는 로컬에 남긴다.

기록 중 오류는 staging과 디렉터리 교체로 복구한다. 복구 자체가 실패하면 백업 위치를 오류로 알린다.
전원 차단·프로세스 강제 종료까지 보장하는 DB 트랜잭션은 아니다.

## 2.1.8 상품·알레르기 적재 전 검증

이 작업은 원본을 수정하거나 새 상품 원본을 만드는 ETL이 아니라, 입력 행별 판정과 집계를 출력한다.
S3 업로드와 DB 적재는 2.1.9에서 수행한다. 실행에는 Python 3.11과 표준 라이브러리만 필요하다.

### 입력과 판정

상품 입력은 products.jsonl 형식이다. 현재 검사하는 필수 필드는 product_id, name, department,
price_krw, is_sold_out, recommendable, allergen_codes_contained, allergen_codes_may_contain,
allergen_verification_status다. 이미지·브랜드 등 원본의 나머지 필드는 재작성하거나 출력하지 않는다.
loadable은 이 검증 범위의 오류가 없다는 뜻이며 전체 원천 스키마 또는 DB의 모든 제약을 검증했다는
의미는 아니다. 실제 적재 전 2.1.9에서 대상 스키마·외래 키와 이 결과의 입력 해시를 대조해야 한다.

- ID는 문자열·비공백·앞뒤 공백 없음이 필수다. 선행 0은 보존하고 trim으로 오류를 숨기지 않는다.
- 동일 상품 ID의 모든 행을 적재 오류로 처리한다. 첫 행을 임의로 채택하지 않는다.
- 가격은 유한한 비음수 숫자다. boolean·문자열 숫자·누락·음수는 오류이며 소수 가격은 Decimal로 보존한다.
- 0원은 적재 검증에서 허용하되 추천에서 NON_POSITIVE_PRICE로 제외한다.
- is_sold_out 필드 누락은 필수값 오류이고 null은 판매 상태 UNKNOWN이다. UNKNOWN과 품절은
  적재 가능하더라도 추천에서 제외한다. 두 판매 상태 별칭이 충돌하면 오류로 기록한다.
- 적재 전 검증의 판매 상태는 필수 원천 필드 is_sold_out을 우선한다. null이면 soldOut=false/true가
  있어도 UNKNOWN을 유지한다. 두 값이 모두 boolean이면서 서로 다르면 SALE_STATUS_CONFLICT다.
  이 우선순위는 검증기 규칙이며 공용 is_candidate나 런타임 추천 정책은 변경하지 않는다.
- 판매 가능이 명시되고 오류가 없을 때만 기존 is_candidate 정책을 추천 판단에 사용한다.
- 알레르기 코드 사전은 code 문자열을 가진 객체 배열이다. 미등록 코드·중복 코드는 구조 오류다.
- 근거 JSONL은 product_id, role(CONTAINED/MAY_CONTAIN), codes 배열, text를 사용한다.
  상품·코드·역할이 맞고 원문이 비어 있지 않아야 추적 근거로 연결한다. 원문은 리포트에 복사하지 않는다.
- 근거 누락·잘못된 근거·고아 근거는 검토 목록으로 남긴다. 함유와 혼입 가능 근거를 바꿔 사용하지 않는다.
- 근거가 연결돼도 독립적인 안전 검증은 아니므로 ALLERGEN_SAFETY_NOT_VERIFIED를 남긴다.
  추천 후보=true는 알레르기 적합성 승인이 아니다. 빈 코드 배열도 안전함의 증거가 아니다.

추가 입력 recipes.jsonl은 recipe_id를 검사한다. ingredient-links.jsonl은 한 행에 recipe_id와
semantic_id(string 또는 null), 선택 product_id를 가진 별도 연결 파일이다. 사전의 승인된 ID에
없거나 null이면 각각 INGREDIENT_MAPPING_UNKNOWN / INGREDIENT_UNMAPPED로 검토한다.
배열 형태인 기존 데모 연결 파일은 이 행 단위 계약으로 변환해 입력해야 하며 자동 변환하지 않는다.
추가 입력을 생략하면 summary.coverage에 NOT_PROVIDED를 명시해 전체 검증 완료와 구분한다.
명시한 추가 파일이 비어 있거나 참조 사전이 깨졌으면 실행 자체를 실패시킨다.
알레르기 근거 파일도 명시했는데 비공백 행이 없으면 종료 코드 2로 실패하고 기존 결과를 보존한다.
근거 파일 자체를 생략한 경우에는 NOT_PROVIDED 및 근거 미확인 검토 항목으로 구분한다.
재료 연결의 product_id는 원본에 존재하는지와 적재 가능한지를 각각 검사한다. 존재하지 않으면
PRODUCT_REFERENCE_NOT_FOUND, 중복·가격·알레르기 코드 등의 오류로 적재 불가하면
PRODUCT_REFERENCE_NOT_LOADABLE이다. 적재 가능하지만 추천 제외인 상품 참조는 허용한다.
이 검증 규칙 보완의 validator_version은 catalog-validation-v1.1이다.

### 실행 예시 (PowerShell, 저장소 루트)

아래 경로는 로컬 입력 위치에 맞게 바꾼다. 원천 파일은 Git 저장소 밖에 둔다.

```powershell
py -3.11 combination-service/scripts/validate_catalog.py `
  --products "C:\private-catalog\products.jsonl" `
  --allergen-dictionary "C:\private-catalog\allergen-code-dictionary.json" `
  --allergen-evidence "C:\private-catalog\allergen-evidence.jsonl" `
  --recipes "C:\private-recipes\recipes.jsonl" `
  --ingredient-links "C:\private-recipes\ingredient-links.jsonl" `
  --output "combination-service/data/validation/local-run"
```

ingredient-links의 승인 사전은 기본 ingredient_synonyms.json을 사용하며 --ingredient-dictionary로
다른 검수 사전을 지정할 수 있다. --products, --allergen-dictionary, --output은 필수다.
앱 서버를 기동하지 않으며 DB 비밀번호·S3 권한·외부 AI 호출이 필요 없다.

출력은 validation-results.jsonl(상품 전체 판정), validation-errors.jsonl(적재·참조 오류),
recommendation-exclusions.jsonl(적재 가능하지만 추천 제외), review-required.jsonl(별도 검토),
summary.json이다. 행 번호·ID·코드만 기록하고 원본 상품명·가격·이미지·알레르기 원문은 포함하지 않는다.
파일은 전용 출력 폴더에 모아 교체하며 기록 실패 시 이전 세대를 복구한다. 입력 파일이 들어 있는
폴더나 관계없는 파일이 있는 폴더를 출력으로 지정하면 실패한다. 생성 결과는 로컬 산출물이며 Git에 올리지 않는다.

건수는 입력 상품 행=적재 가능+적재 불가, 적재 가능=추천 가능+추천 제외로 대조한다.
빈 줄은 입력 행 수에서 제외하고 잘못된 JSON·중복 JSON 키·객체가 아닌 행은 오류 행으로 센다.
여러 사유가 한 행에 붙을 수 있으므로 사유별 집계의 합은 상품 수와 다를 수 있다.
레시피·근거·연결 행의 진단은 scope로 구분하며 상품 행 건수에 더하지 않는다.
summary.sources는 입력 역할별 SHA-256과 행 수를 남겨 원천 버전을 추적한다.

종료 코드는 0=검증 오류 없음(검토 필요 항목은 있을 수 있음), 1=오류 리포트 생성,
2=입력·참조 파일·출력 문제로 실행 실패다. 2에서는 기존 결과를 성공 결과로 덮어쓰지 않는다.

### 가상 데이터 테스트

```powershell
Push-Location combination-service
py -3.11 -m pytest tests/test_product_validation.py tests/test_allergen_validation.py tests/test_catalog_validation.py -v
Pop-Location
```

테스트는 실제 상품 원본을 읽지 않는다. 정상·중복·공백 ID·가격 누락·판매 상태 미확인·근거 누락·
재료 미매핑·행 수 대조·원본 보존·리포트 원문 미포함·출력 실패 복구를 가상 입력으로 확인한다.
Docker의 Python 3.11에서도 전체 pytest가 실행된다.
