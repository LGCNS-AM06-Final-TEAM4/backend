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
