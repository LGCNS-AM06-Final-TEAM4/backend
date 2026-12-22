# 데이터 검증과 배포 확인

상품 원본·상품별 속성·리뷰·알레르기 근거는 저장소와 Docker 컨텍스트에 포함하지 않는다.
Dockerfile.dockerignore는 앱·테스트·도구 및 검토된 JSON 세 파일만 허용한다.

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

recipe_review_policy.json의 excluded_recipe_ids는 입력 검증 후, 레시피·재료 연결 생성 전에 적용한다.
manifest에 입력 건수·제외 건수·출력 건수·정책 버전을 기록한다.
모두 제외되면 기존 출력을 보존하고 실패한다. menu_type_overrides 등 다른 검수 정책은 이 도구에서
자동 적용하지 않는다. 이 도구의 역할은 최종 레시피 입력 검증·제외·내보내기다.

is_candidate는 원천 is_sold_out과 공유 API soldOut을 모두 받는다.
어느 하나라도 true면 제외하고 잘못된 타입은 오류로 처리한다.
이는 입력 호환 처리이며 외부 API용 응답 직렬화나 전체 상품 적격성 검증을 구현한 것은 아니다.

## Docker 확인

저장소 루트에서 Docker Desktop/Engine을 실행한 뒤:

```sh
python combination-service/scripts/check_container.py
```

공용 Dockerfile로 빌드하면서 Node 테스트와 pytest를 실행하고,
최종 이미지로 컨테이너를 띄워 실제 lifespan 이후 health=UP을 확인한다.
포트를 외부로 열지 않고 실제 비밀번호·상품 원본·볼륨을 사용하지 않는다.
최종 이미지에는 기동 필수 재료 사전을 넣고 Node·scripts·테스트는 복사하지 않는다.
검증 컨테이너는 성공·실패 모두 정리하며 빌드 이미지는 로컬에 남긴다.

기록 중 오류는 staging과 디렉터리 교체로 복구한다. 복구 자체가 실패하면 백업 위치를 오류로 알린다.
전원 차단·프로세스 강제 종료까지 보장하는 DB 트랜잭션은 아니다.
