# 3.4.5 AI 호출 지표와 traceId

외부 AI가 늦거나 실패할 때 무엇이 일어나는지, 그것을 지표와 로그로 어떻게 확인하는지 정리한다.

## 단계별 시간 제한과 실패 처리

| 단계 (`stage`) | 시간 제한 | 실패하면 |
|---|---|---|
| `extract` 조건 추출 | SDK 8초, API 전체 10초 | 504 `AI_TIMEOUT` 또는 502 `AI_RESPONSE_FAILED`. 요청은 `FAILED`로 저장한다 |
| `stt` 음성 인식 | `STT_TIMEOUT_SECONDS` | 504 `STT_TIMEOUT` 또는 502. 대신 쓸 결과가 없다 |
| `stt_postprocess` 음성 문장 교정 | `STT_POSTPROCESS_TIMEOUT_SECONDS`와 남은 음성 인식 시간 중 짧은 쪽 | 교정 전 문장을 그대로 쓴다 |
| `side_reasons` 간식·음료 추천 이유 | `OPENAI_TIMEOUT_SECONDS`, 작업 전체 120초 | 미리 정한 문장을 쓴다. 메인 조합은 그대로 저장한다 |

자동 재시도는 하지 않는다. 이미지 생성은 API를 연동한 뒤에 추가한다.

## 지표

`GET /metrics`에서 읽는다. 라벨에는 사용자 ID, 발화, 모델 응답을 넣지 않는다.

| 이름 | 라벨 | 뜻 |
|---|---|---|
| `combination_ai_calls_total` | `stage`, `provider`, `status` | AI 호출 수. `status`는 `SUCCESS`, `TIMEOUT`, `CANCELED`, `ERROR` |
| `combination_ai_call_duration_seconds` | `stage`, `provider` | 호출 하나에 걸린 시간 |
| `combination_ai_tokens_total` | `stage`, `provider`, `direction` | 쓴 토큰 수 (`input`, `output`). 음성 인식은 세지 않는다 |
| `combination_ai_fallbacks_total` | `stage`, `reason` | AI 답 없이 대신 쓴 결과의 수 |

- `LLM_MODE=mock`이면 AI를 부르지 않으므로 호출 수도 늘지 않는다.
- 음성 문장 교정은 AI가 답했어도 형식이 틀리거나 뜻이 바뀌면 `SUCCESS`이면서 대체 횟수(`invalid_response`, `guardrail`)도 함께 늘어난다.
- 작업 처리 프로세스(worker)는 포트가 없어 Prometheus가 지표를 모으지 못한다. worker가 부른 `side_reasons`는 `ai_call` 로그와 `ai_call_log` 테이블에서 확인한다.
- Grafana 화면은 `infra/monitoring/grafana/yorijori.json`의 "AI 호출 수", "AI 응답 시간 p95", "AI 대체 결과 사용"이다.

## traceId

요청 하나를 API부터 worker까지 같은 값으로 찾는다.

1. API는 `X-Trace-Id` 요청 헤더가 영문·숫자·`-` 8~64자이면 그대로 쓰고, 아니면 새로 만든다.
2. 모든 응답의 `X-Trace-Id` 헤더에 넣는다. 응답 본문은 바뀌지 않는다.
3. 조합 작업을 접수할 때 `ai_generation_job.snapshot`에 `traceId`로 저장한다. DB 구조는 바뀌지 않는다.
4. worker는 저장된 값을 이어서 쓴다. 값이 없는 예전 작업은 새 값을 만든다.

```text
2027-01-05 10:00:00,000 INFO traceId=4f0c… app.core.metrics ai_call stage=extract provider=openai status=TIMEOUT ms=8003 input_tokens=None output_tokens=None
2027-01-05 10:00:05,000 INFO traceId=4f0c… app.services.job_worker Generation started job=…
```

- 로그에는 주소의 경로 틀(`/requests/{requestId}`)만 남기고 검색어와 발화는 남기지 않는다. 주소 전체를 남기는 `httpx`와 `httpx2`의 INFO 로그는 껐다.
- uvicorn이 직접 쓰는 접속 로그와 오류 상세에는 traceId가 없다. 예상하지 못한 오류는 `Unexpected failure type=…` 줄에서 traceId를 찾는다.
- gateway와 Java 서비스는 이 값을 아직 쓰지 않는다.

## 확인

```powershell
python -m pytest tests/test_ai_monitoring.py
```

실제 OpenAI SDK를 로컬 가짜 서버에 연결해 늦은 응답과 500 응답을 확인한다. 외부 호출은 없다.
