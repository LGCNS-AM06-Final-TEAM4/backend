# S-05 음성 입력 → API-CMB-001

FE 연동 경로는 `POST /api/v1/ai-shopping/transcriptions` 이다. 로그인한 사용자가 녹음을 마친 시점에 한 파일을 보낸다. 실시간 스트리밍은 지원하지 않는다. Gateway에 로그인 토큰을 보내고 사용자 ID는 직접 지정하지 않는다.

```js
const form = new FormData();
form.append("file", recordingBlob, "speech.webm");
const response = await fetch("/api/v1/ai-shopping/transcriptions", {
  method: "POST", headers: { Authorization: "Bearer " + token }, body: form
});
const { data, error } = await response.json();
if (!response.ok) throw new Error(error.code);
transcript.value = data.utterance;
```

FormData의 `Content-Type`과 boundary는 브라우저가 지정한다. 기존 오디오 본문도 지원한다. WAV, WebM, MP3, MP4, Ogg 중 하나로 최대 8 MiB, 60초까지 보낼 수 있다.

성공 시 HTTP 200과 아래 응답을 받는다.

```json
{"success":true,"data":{"inputType":"VOICE","utterance":"집들이 네 명"},"error":null}
```

다시 말하기는 이 경로를 재호출한다. 다음 버튼에서는 편집·누적한 `utterance`와 `inputType=VOICE`, `cookMode=COOK` 또는 `PREPARED`를 `POST /api/v1/ai-shopping/requests`로 한 번 보낸다. STT 호출은 장보기 요청을 생성하지 않는다.

- `400 VALIDATION_ERROR` / `INVALID_AUDIO` / `NO_SPEECH`: 녹음을 확인하고 다시 말한다.
- `413 AUDIO_TOO_LARGE` / `AUDIO_TOO_LONG` / `TRANSCRIPT_TOO_LONG`: 녹음을 줄인다. `415`는 미지원 MIME이다.
- `401`: 재로그인.
- `502 STT_FAILED`: OpenAI STT API 호출 중 네트워크/HTTP/429/5xx/비정상 응답 오류 또는 로컬 추론 오류.
- `503 SERVICE_UNAVAILABLE`: `STT_ENABLED=false`, `LLM_MODE=mock` 외부 호출 차단, `OPENAI_API_KEY` 누락/플레이스홀더, 또는 동시성 한도 초과(혼잡).
- `504 STT_TIMEOUT`: 1단계 STT 전사 제한 시간(`STT_TIMEOUT_SECONDS`) 초과.

## 이중화 STT 및 2단계 후보정 파이프라인

`combination-service`는 `STT_BACKEND=openai|local` 이중화 구조와 2단계 LLM 후보정 파이프라인을 지원한다.

1. **업로드 검증 및 인메모리 디코딩**:
   - 최대 8 MiB·지원 MIME 확인 후 PyAV로 16kHz mono float32 PCM(최대 60초)을 인메모리 디코딩한다.
   - `STT_BACKEND=openai` 경로에서는 디코딩된 PCM의 RMS 에너지가 임계값(`0.0008`) 미만인 무음·극저음량을 OpenAI 호출 전에 즉시 `400 NO_SPEECH`로 차단한다.
2. **동시성 제어 및 `LLM_MODE=mock` 외부 호출 차단**:
   - `STT_BACKEND=openai`: `STT_MAX_CONCURRENT`(기본 `8`) 기반 non-blocking 슬롯 제어(초과 시 `503 SERVICE_UNAVAILABLE`). `LLM_MODE=mock`이면 `OPENAI_API_KEY` 설정 여부와 무관하게 SDK 생성·외부 호출 없이 즉시 `503 SERVICE_UNAVAILABLE`를 반환한다.
   - `STT_BACKEND=local`: CPU 추론 보호를 위해 프로세스당 1슬롯 non-blocking lock을 유지한다.
3. **1단계 STT (`openai` 기본 / `local` 기준선)**:
   - `openai`: 16kHz mono float32 PCM을 인메모리 16-bit PCM WAV 바이트로 변환해 OpenAI Audio Transcriptions API(`OPENAI_STT_MODEL`, 기본 `gpt-4o-mini-transcribe`, `AsyncOpenAI(..., max_retries=0)`)에 일반 장보기 도메인 프롬프트(특정 알레르기 재료명·구체 금액 제외)와 함께 전송한다.
     - 반복·상투 환각 또는 초기 프롬프트 에코가 감지되면 2단계 후보정을 호출하지 않고 즉시 `400 NO_SPEECH`로 차단한다.
     - 1단계 타임아웃은 `504 STT_TIMEOUT`, 네트워크/429/5xx/API/비정상 응답 오류는 `502 STT_FAILED`, 키 미설정·`LLM_MODE=mock`은 `503 SERVICE_UNAVAILABLE`로 구분한다.
   - `local`: 3.9.3 / 3.11.2 기준선 비교를 위해 `origin/develop`과 동일한 `decode_recording` → `faster-whisper`(`WHISPER_MODEL_SIZE`, 기본 `medium`, `language="ko", vad_filter=True`) 경로를 그대로 유지한다(초기 프롬프트·추가 필터·RMS 사전 차단 미적용).
4. **2단계 `GPT-5.4 mini` 후보정 (`STT_POSTPROCESS_ENABLED=true`)**:
   - 1단계 원문을 `OPENAI_STT_POSTPROCESS_MODEL`(미설정 시 `OPENAI_MODEL`, 기본 `gpt-5.4-mini`)로 교정한다(`AsyncOpenAI(..., max_retries=0)`, `json_object`, `max_completion_tokens=512`, `gpt-5` 계열 `reasoning_effort="none"`, 비-`gpt-5` `temperature=0.0`, 기본 타임아웃 `STT_POSTPROCESS_TIMEOUT_SECONDS=3.5`).
   - 전체 요청 마감(`STT_TIMEOUT_SECONDS`)을 1단계·2단계로 분리 추적해, 1단계 성공 후 2단계에서 남은 시간이 소진되거나 `min(STT_POSTPROCESS_TIMEOUT_SECONDS, remaining)`을 초과하면 **`504` 대신 1단계 원문을 `200 OK`로 안전 반환**한다.
   - **가드레일 & 안전 폴백**:
     - 유사도 비교 이전에 알레르기 대상·극성(사전 외 임의 대상 포함, 변형 `알러지`/`알레르지`/`알러기`/`알로지`→`알레르기` 정규화 및 해당 알레르겐과 직접 결합된 로컬 자기정정만 예외 허용), 대상별·순서별 인원·수량(아라비아 단독 숫자, 한글 독립형·관형형 수사, `명`/`분`/`개` 등 분류사 통합 검증 및 추정 부사 `"한"` 오탐 방지), 금액·복합 한글/혼합 금액과 상한·하한 비교 한정사(`이하`/`미만`/`이내`/`밖에` 등), 보유·부재 대상·극성(`있어`/`없어`), 제외·대조 구절(`빼줘`/`빼고`/`제외`/`피해` 및 `"김밥 말고 샌드위치"`/`"새우 말고 오징어 주세요"` 등 `"X 말고 Y"`), 부정어(단독 1글자 `못`/`안` 및 붙여쓰기 `못먹어요`/`안넣어줘` 등), 길이 급변을 구조 검증하고, 잔여 내용어 삭제·치환·순서 역전은 fail-closed로 차단한다(동일 수치 표기 정규화·명시적 발음 교정·스코프 한정 자기정정만 예외 허용).
     - `LLM_MODE=mock`, `OPENAI_API_KEY` 미설정, 타임아웃, 429/5xx, JSON 파싱 실패, 가드레일 위반 시 경고 로그만 남기고 **1단계 원문(raw transcript)을 그대로 반환**한다.

## `OPENAI_STT_MODEL` 전환 안내 (`gpt-transcribe` 호환성 및 모델별 인자 분기)

- 기본값은 `OPENAI_STT_MODEL=gpt-4o-mini-transcribe`를 유지한다.
- OpenAI 공식 음성 전사 가이드(`https://developers.openai.com/api/docs/guides/transcription`) 기준으로 `gpt-4o-mini-transcribe`는 **2027-02-26 종료 예정**이며, 후속 모델 `gpt-transcribe`는 `languages` 파라미터를 지원한다. 필요 시 환경변수 `OPENAI_STT_MODEL=gpt-transcribe`(또는 `gpt-transcribe-*` 스냅샷)로 모델 ID만 교체해 전환할 수 있다.
- **모델별 언어 인자 분기**:
  - `gpt-4o-mini-transcribe` / `gpt-4o-transcribe` / `whisper-1` 등 기존 모델: `language="ko"` 전달 (`extra_body` 미전달).
  - `gpt-transcribe` 및 `gpt-transcribe-*` 접두 모델: 공식 `languages` 파라미터에 맞춰 `language`를 전달하지 않고 `extra_body={"languages": ["ko"]}` 전달.
- **검증 범위 구분**: 현재 저장소 venv의 `openai==2.54.0` SDK(`AsyncOpenAI.audio.transcriptions.create`, `max_retries=0`, `extra_body={"languages": ["ko"]}`, `prompt=...`)에서 `model="gpt-transcribe"` 직렬화·응답 처리에 대한 **SDK 모의(Mock) 직렬화 검증만 완료**되었으며, **실 OpenAI API 호출은 미검증** 상태이다.

## 3.9.3 비교 실험용 환경변수 전환 예시

### 기준선 (`local` faster-whisper medium, 후보정 비활성)

```env
STT_ENABLED=true
STT_BACKEND=local
STT_POSTPROCESS_ENABLED=false
WHISPER_MODEL_SIZE=medium
WHISPER_DEVICE=cpu
WHISPER_COMPUTE_TYPE=int8
STT_TIMEOUT_SECONDS=30
```

### 개선안 (`openai` gpt-4o-mini-transcribe + GPT-5.4 mini 후보정)

```env
LLM_MODE=live
STT_ENABLED=true
STT_BACKEND=openai
OPENAI_API_KEY=<발급받은 OpenAI API 키>
OPENAI_STT_MODEL=gpt-4o-mini-transcribe
STT_POSTPROCESS_ENABLED=true
OPENAI_STT_POSTPROCESS_MODEL=gpt-5.4-mini
STT_POSTPROCESS_TIMEOUT_SECONDS=3.5
STT_MAX_CONCURRENT=8
STT_TIMEOUT_SECONDS=30
```

## 서버 및 프라이버시 원칙

- 신뢰하는 Gateway 뒤에서만 `TRUST_GATEWAY=true`를 사용한다. `STT_ENABLED` 기본값은 `false`, `LLM_MODE` 기본값은 `mock`이며, 이 상태에서는 `OPENAI_API_KEY` 없이도 서비스가 정상 기동하고 외부 OpenAI 호출이 발생하지 않는다.
- **음성 파일 미저장·전사 후 즉시 폐기 및 외부 전송 고지**: 업로드된 녹음 데이터와 디코딩된 PCM/WAV 바이트는 서버 디스크나 DB에 저장하지 않고 인메모리에서만 처리한 뒤 요청 종료와 함께 즉시 폐기한다. 변환문 또한 이 엔드포인트에서 DB에 저장하거나 로그로 남기지 않는다. 다만 `STT_BACKEND=openai` 또는 `STT_POSTPROCESS_ENABLED=true`(`LLM_MODE=live`) 사용 시 녹음 오디오(16kHz WAV)와 전사 텍스트가 외부 OpenAI API로 전송되므로, 서비스 공개 전 사용자 안내·동의 필요 여부를 팀 차원에서 검토·반영한다.
- `/api/v1/combinations/health`는 기존 `whisper_model` 하위 호환 필드와 함께 `stt_backend`, `stt_model`, `stt_postprocess_enabled`를 노출한다.
