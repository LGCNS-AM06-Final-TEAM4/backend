# 이벤트 카드 연동

[명세 gid 104](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit?gid=104) · [공용 작업 #129](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/129) · [FE #58](https://github.com/LGCNS-AM06-Final-TEAM4/frontend/pull/58)

migrations/apply.psql로 007_event_cards.sql까지 적용한다. 기본 EventRuntime은 요청 FK로 연결된
ai_event_card_run에 입력과 상태를 기록한다. 응답 후 FastAPI BackgroundTasks에서 조건별
컨셉을 생성한다. 별도 큐와 자동 재실행은 없다. 생성 중 서버가 중단되면 접수 후 최대 120초까지 RUNNING 상태가 유지되어 새 키로 재시도해도 409 JOB_ALREADY_RUNNING을 반환한다. 기한이 지나면 조회 시 FAILED로
판정하고 새 키로 다시 접수한다. 만료된 실행은 결과를 저장할 수 없다.
카드 문구는 템플릿으로 만든 뒤 `LLM_MODE=live`이면 `app/services/card_texts.py`가 OpenAI(`OPENAI_CONCEPT_MODEL`, 기본 gpt-5.4-mini)에
한 번 요청해 요리 이름 앞의 짧은 제목과 설명의 마지막 한 문장을 바꾼다. 요리 이름, 인분, 예산, 기획전 이름과 날짜는 코드가 정한 값을 그대로 쓴다.
사용자가 말한 문장 전체와 알레르기, 예산은 보내지 않는다. 숫자나 영문, 건강·할인·빠른 조리 같은 표현이 있거나 너무 길면 그 부분만 템플릿 문구를 쓰고,
오류가 나거나 8초 안에 답이 없으면 모두 템플릿 문구를 쓴다. 밀키트와 완제품 카드는 제목만 바꾸고 상품 설명은 그대로 둔다.
레시피와 상품에 조리시간 정보가 없어 말한 조리시간은 카드에 표시하지 않는다. 요리모드는 예산으로 요리를 고르지 않으므로
예산은 PERSONAL 카드에 `예산 30,000원 참고`로만 표시하고 `이내`라고 쓰지 않는다.
imageStatus=FAILED, imageUrl=null은 카드 생성 실패와 구분하며 화면에는 제목과 설명만 보여준다.
SEASON은 기획전 카드다. 요리할 날(없으면 오늘, 한국 시간)부터 14일 안에 명절이나 기념일이 있으면 그날의 요리를 보여주고
제목은 `설날 기획전 · 떡국` 형식이다. 나머지 세 장은 원래 상황의 1~3순위 요리를 유지한다. 집들이·생일·가족모임·일상 식사처럼
집에서 차리는 상황에만 적용하고, 요청한 요리가 있거나 조건에 맞는 명절 요리가 없으면 계절 카드를 보여준다. 발렌타인데이와
화이트데이는 디저트를, 11월 11일은 가래떡데이로 떡볶이를 기획전 카드 한 장에만 보여준다. 스승의 날처럼 선물용 베이킹이 중심인 다른 날은 제외한다. 해마다 바뀌는 날은 `app/services/situations.py`의 `MOVING_DAYS`에 2030년까지 있다.
PERSONAL은 명시한 요리·시간·예산 등 요청 조건 기준이며 프로필 추천은 포함하지 않는다.
#129 연결 시 app.state.shopping_jobs를 교체한다. 자체 실행하는 공급자는 execute를 노출하지 않는다.

- CMB-004는 요청 행을 잠근 뒤 사용자·키별 명령에 요청 ID와 확정 revision을 고정한다.
  동일 키의 다른 판은 422다. 이전 판도 실행 중이면 다른 키를 409로 차단한다.
  start_cards는 동일 세션에 RUNNING 작업과 입력 스냅샷을 저장하고 커밋 뒤 실행한다.
  자체 커밋이나 사전 외부 발송은 금지한다. read는 동일 작업 ID로 최신 상태를 읽는다.
- CMB-006은 공용 저장소에서 type=EVENT_CARDS, jobId, requestId, status, stage, errorCode를
  반환한다. 카드 작업에는 조합 resultId를 만들지 않는다. 성공 시 카드를 함께 공개한다(0~4장).
- 카드 조회(CMB-005)는 생성 전·생성 중·실패면 404 EVENT_CARDS_NOT_READY다. 생성은 끝났지만 조건에 맞는 요리가
  없으면 200에 빈 `cards`를 준다. 같은 조건으로 다시 요청해도 결과가 같으므로 조건을 바꾸도록 안내한다.
- 카드 조회 응답의 `totalCount`는 `cards`에 담긴 카드 수(0~4)다.
- CMB-010은 접수 트랜잭션에서 selected_card로 소유자·현재 카드 ID·판을 검사하고
  반환한 카드와 조건을 복사해 보관한다. jobId와 eventCardId는 별개다.
- FE에서 utterance → text, conditionChips[].label → conditions, eventCardId → id로 연결한다.
  type 순서대로 DUDU_PICK → dudu, SEASON → season, PERSONAL → custom, DEFAULT → classic이다.
  PENDING·FAILED에는 null을 반환한다. PENDING이 있으면 카드 조회를 2~3초 간격으로 다시 불러 이미지를 채운다.
- 실연동 검증은 #129 연동 뒤 PostgreSQL에서 동시 접수, 커밋 실패 롤백,
  카드 생성 → 상태 조회 → 카드 선택 → 조합 생성을 확인한다. 기본 앱 실행 검증과 공급자 계약 테스트를 분리했다.

## 카드 이미지

조리모드(`PREPARED`)는 이미지를 만들지 않고 추천 상품의 이미지를 바로 READY로 보여준다([조리모드](generation-data.md#조리모드prepared)).
아래는 요리모드의 규칙이며 카드 네 장 모두 같다.

1. 레시피·장면·테마가 같은 이미지가 `ai_card_image`에 있으면 재사용한다. 승인(APPROVED) 이미지를 먼저, 없으면 가장 최근의
   미검수(UNREVIEWED) 이미지를 쓴다. 탈락(REJECTED) 이미지는 쓰지 않는다.
2. 없으면 카드를 PENDING으로 먼저 공개하고, 영어 프롬프트 작성 → 이미지 생성 → S3 저장 순서로 한 장씩 READY로 바꾼다.
   새 이미지는 미검수로 기록한다.
3. 만들지 못하면 FAILED다. 접수 후 120초가 지난 PENDING도 조회할 때 FAILED로 본다.

- 표에 없는 상황은 상황 이름 자체를 장면으로 쓰므로 다른 상황의 사진을 빌려 오지 않는다.
- 두두픽은 "공룡 테마", "우주 컨셉"처럼 말한 테마를 이미지에만 반영한다. 레시피는 그대로다.
- 프롬프트에는 상황과 장면을 함께 전달한다. 같은 일상 식사도 집과 사무실의 배경이 다르다.
- 같은 이미지를 동시에 요청하면 `ai_card_image_claim`에 먼저 등록한 요청만 만들고, 나머지는 기다렸다가 그 이미지를 쓴다.
  만들던 서버가 멈추면 등록은 150초 뒤에 풀린다. 그사이 다른 요청이 넘겨받았으면 늦게 끝난 요청의 이미지는 저장하지 않는다.
- S3에 올린 뒤 DB 저장이 실패하면 같은 파일로 1초마다 다시 저장한다. 한 이미지의 오류는 다른 이미지에 영향을 주지 않는다.
- `IMAGE_PROVIDERS` 순서로 요청하고, 한 서버가 실패하거나 하루 한도를 다 쓰면 다음 서버에 요청한다. 한도는
  `CLOUDFLARE_DAILY_LIMIT`(기본 10장, 한국 시간 오전 9시에 새로 셈)과 `GPU_DAILY_LIMIT`(기본 50장, 자정에 새로 셈)이다.
  호출 직전에 `ai_image_usage`에서 한 장을 확보하고, 서버가 오류로 거절했거나 연결되지 않으면 돌려놓는다. 응답 시간이
  초과되면 이미 만들었을 수 있어 돌려놓지 않는다.
- `LLM_MODE=live`, `S3_IMAGE_BUCKET`, `S3_IMAGE_PUBLIC_BASE_URL`과 이미지 서버 키가 모두 있어야 새로 만든다.
  S3 이름과 권한은 infra/aws/base/image_upload.tf가 준비한다. 태스크 역할은 올리기만 할 수 있어 파일 유무는 DB로 판단한다.
- 승인 이미지는 `scripts/import_approved_images.py`로 올린다. `--upload`는 S3에 파일을, `--sql`은 DB에 넣을 SQL을 만든다.
- 탈락시킬 때는 `UPDATE combination.ai_card_image SET status = 'REJECTED' WHERE s3_key = '...'`를 실행한다.
  이미 만든 카드와 조합에도 바로 적용된다. 보여줄 때마다 상태를 확인해 카드는 FAILED로, 조합은 `imageUrl`을 비워 내려준다.
  조합은 탈락 뒤에 다시 저장하거나 수정하면 비운 값이 저장되고 order-service에도 전달된다. 그 전에 order-service가
  저장한 주소와 S3 파일은 그대로 남는다.

확인 결과(2026-12-29): 453장을 검수해 264장을 승인했다. 상황 98개의 카드 392장에 이 규칙을 적용하면 승인 이미지를
재사용하는 카드는 4장이다. 승인 이미지가 예전 추천 요리로 만들어져 지금 추천하는 요리와 거의 겹치지 않기 때문이다.
승인 이미지가 없는 요리 113가지는 자주 추천되는 것부터 만든다.
