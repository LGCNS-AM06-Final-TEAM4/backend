# S-05 음성 입력 → API-CMB-001

FE 연동 제안 경로는 POST /api/v1/ai-shopping/transcriptions 이다. 로그인한 사용자가 녹음을 마친 시점에 한 파일을 보낸다. 실시간 스트리밍은 지원하지 않는다. Gateway에 로그인 토큰을 보내고 사용자 ID는 직접 지정하지 않는다.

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

FormData의 Content-Type과 boundary는 브라우저가 지정한다. 기존 오디오 본문도 지원한다. WAV, WebM, MP3, MP4, Ogg 중 하나로 최대 8 MiB, 60초까지 보낼 수 있다.

성공 시 HTTP 200과 아래 응답을 받는다.

```json
{"success":true,"data":{"inputType":"VOICE","utterance":"집들이 네 명"},"error":null}
```

다시 말하기는 이 경로를 재호출한다. 다음 버튼에서는 편집·누적한 utterance와 inputType=VOICE, cookMode=COOK 또는 PREPARED를 POST /api/v1/ai-shopping/requests로 한 번 보낸다. STT 호출은 장보기 요청을 생성하지 않는다.

- 400 VALIDATION_ERROR / INVALID_AUDIO / NO_SPEECH는 녹음을 확인하고 다시 말한다.
- 413 AUDIO_TOO_LARGE / AUDIO_TOO_LONG / TRANSCRIPT_TOO_LONG은 녹음을 줄인다. 415는 미지원 MIME이다.
- 401은 재로그인, 502 STT_FAILED / 503 SERVICE_UNAVAILABLE / 504 STT_TIMEOUT은 재시도 또는 텍스트 전환을 제공한다.

## 서버

신뢰하는 Gateway 뒤에서만 TRUST_GATEWAY=true를 사용한다. STT_ENABLED 기본값은 false이다. WHISPER_MODEL_SIZE에 배포 환경에서 사용할 모델 이름 또는 미리 받은 로컬 디렉터리를 지정한다. 모델은 프로세스당 최초 요청에 로드된다. 모델 파일은 저장소에 포함하지 않는다. STT_TIMEOUT_SECONDS 기본값은 30초이고 시간 초과 후에도 실제 추론 종료까지 프로세스당 한 작업 제한을 유지한다. 원본 녹음과 변환문은 이 엔드포인트에서 DB에 저장하지 않는다.
