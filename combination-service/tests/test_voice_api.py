import asyncio
import json
import re
import wave
from io import BytesIO
from types import SimpleNamespace

import httpx
import numpy as np
import pytest
from httpx import ASGITransport, AsyncClient
from openai import (
    APIConnectionError,
    APITimeoutError,
    AsyncOpenAI,
    InternalServerError,
    RateLimitError,
)

from app.api import voice
from app.services import stt_postprocess, stt_service
from app.services.stt_service import (
    KOREAN_GROCERY_INITIAL_PROMPT,
    OpenAISTTService,
    WhisperSTTService,
    compute_audio_rms,
    decode_recording,
)

URL = "/api/v1/ai-shopping/transcriptions"


def wav(seconds=1, amplitude=3000):
    """Synthesize a valid mono WAV recording (audible 440Hz tone by default)."""
    sample_rate = 8000
    t = np.arange(int(sample_rate * seconds), dtype=np.float64) / sample_rate
    pcm = (np.sin(2.0 * np.pi * 440.0 * t) * amplitude).astype("<i2")
    data = BytesIO()
    with wave.open(data, "wb") as w:
        w.setparams((1, 2, sample_rate, 0, "NONE", "NONE"))
        w.writeframes(pcm.tobytes())
    return data.getvalue()


def silent_wav(seconds=1):
    """Synthesize a pure-silence WAV recording (RMS == 0.0)."""
    return wav(seconds=seconds, amplitude=0)


def _enable_live_openai(c, *, model: str = "gpt-4o-mini-transcribe", postprocess: bool = True):
    c.app.state.settings.llm_mode = "live"
    c.app.state.settings.stt_backend = "openai"
    c.app.state.settings.openai_api_key = "sk-test-openai-key"
    c.app.state.settings.openai_stt_model = model
    c.app.state.settings.stt_postprocess_enabled = postprocess


def test_synthetic_wav_rms_levels():
    audible_samples = decode_recording(wav())
    silent_samples = decode_recording(silent_wav())
    assert compute_audio_rms(audible_samples) > 0.05
    assert compute_audio_rms(silent_samples) == 0.0


def test_initial_prompt_contains_no_specific_allergen_or_budget():
    for forbidden in ("땅콩", "새우", "우유", "계란", "달걀", "3만원", "4만원", "5만원", "만원", "천원"):
        assert forbidden not in KOREAN_GROCERY_INITIAL_PROMPT
    assert not re.search(r"(?:^|[\s,])밀(?=$|[\s,.])", KOREAN_GROCERY_INITIAL_PROMPT)
    assert not re.search(r"\d+\s*인분", KOREAN_GROCERY_INITIAL_PROMPT)


def test_form_to_conditions_local_whisper_matches_origin_develop_baseline(shopping, monkeypatch):
    """Local Whisper baseline calls transcribe(samples, language='ko', vad_filter=True) verbatim."""
    c, _ = shopping
    c.app.state.settings.stt_backend = "local"
    c.app.state.settings.stt_postprocess_enabled = False

    def fake(samples, language, vad_filter):
        assert language == "ko" and vad_filter is True and len(samples) == 16000
        return [SimpleNamespace(text=" 집들이 네 명 ")], None

    monkeypatch.setattr(
        WhisperSTTService, "_load_model", lambda self: SimpleNamespace(transcribe=fake)
    )
    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    data = r.json()["data"]
    assert data == {"inputType": "VOICE", "utterance": "집들이 네 명"}
    assert (
        c.post("/api/v1/ai-shopping/requests", json=data).json()["data"]["conditions"]["headcount"]
        == 4
    )
    assert (
        "multipart/form-data"
        in c.get("/openapi.json").json()["paths"][URL]["post"]["requestBody"]["content"]
    )


def test_local_whisper_baseline_has_no_rms_prompt_or_hallucination_additions(shopping, monkeypatch):
    """3.9.3/3.11.2 baseline parity: local path does not RMS-block or filter Whisper output."""
    c, _ = shopping
    c.app.state.settings.stt_backend = "local"
    c.app.state.settings.stt_postprocess_enabled = False
    observed_kwargs: list[dict] = []

    def exact_origin_signature(samples, *, language, vad_filter):
        observed_kwargs.append({"language": language, "vad_filter": vad_filter})
        # Low-prob / repeated segments remain untouched as in origin/develop.
        return [
            SimpleNamespace(
                text="감사합니다 감사합니다 감사합니다 감사합니다 감사합니다 감사합니다 감사합니다 감사합니다",
                no_speech_prob=0.95,
                avg_logprob=-2.0,
            )
        ], None

    monkeypatch.setattr(
        WhisperSTTService,
        "_load_model",
        lambda self: SimpleNamespace(transcribe=exact_origin_signature),
    )
    # Even silent_wav() is passed through decode_recording directly to WhisperModel.transcribe.
    r = c.post(URL, files={"file": ("silent.wav", silent_wav(), "audio/wav")})
    assert r.status_code == 200
    assert observed_kwargs == [{"language": "ko", "vad_filter": True}]
    assert r.json()["data"]["utterance"].startswith("감사합니다")


@pytest.mark.parametrize(
    "data,status,code",
    [
        (b"", 400, "VALIDATION_ERROR"),
        (b"bad", 400, "INVALID_AUDIO"),
        (wav(61), 413, "AUDIO_TOO_LONG"),
    ],
)
def test_invalid(shopping, data, status, code):
    c, _ = shopping
    r = c.post(URL, content=data, headers={"Content-Type": "audio/wav"})
    assert (r.status_code, r.json()["error"]["code"]) == (status, code)


def test_limits(shopping, monkeypatch):
    c, _ = shopping
    monkeypatch.setattr(voice, "MAX_BYTES", 3)
    f = ("a.webm", b"abc", "audio/webm; codecs=opus")
    assert c.post(URL, files={"audio": f}).status_code == 400
    assert c.post(URL, files=[("file", f), ("file", f)]).status_code == 400
    assert c.post(URL, files={"file": ("x", b"1234", "audio/wav")}).status_code == 413
    assert c.post(URL, files={"file": ("x", b"123", "text/plain")}).status_code == 415
    assert c.post(URL, content=b"1234", headers={"content-type": "audio/webm"}).status_code == 413
    c.headers.pop("X-User-Id")
    assert c.post(URL, files={"file": f}).status_code == 401


def test_unavailable(shopping, monkeypatch):
    c, _ = shopping
    c.app.state.settings.stt_backend = "local"

    def post():
        return c.post(URL, files={"file": ("x", b"abc", "audio/ogg")})

    with voice.busy:
        assert post().status_code == 503
    monkeypatch.setattr(voice, "transcribe", lambda *_: " ")
    assert post().json()["error"]["code"] == "NO_SPEECH"

    def fail(*args):
        raise RuntimeError("private")

    monkeypatch.setattr(voice, "transcribe", fail)
    r = post()
    assert r.status_code == 502 and "private" not in r.text
    c.app.state.settings.stt_enabled = False
    assert post().status_code == 503


def test_inference_timeout(shopping, monkeypatch):
    from threading import Event

    c, _ = shopping
    c.app.state.settings.stt_backend = "local"
    finished = Event()

    def delayed(*args):
        finished.wait(timeout=2)
        return "ok"

    monkeypatch.setattr(voice, "transcribe", delayed)
    c.app.state.settings.stt_timeout_seconds = 0.05

    def post():
        return c.post(URL, files={"file": ("x", b"abc", "audio/webm")})

    try:
        assert post().status_code == 504
        assert post().status_code == 503
    finally:
        finished.set()


def test_browser_webm(shopping, monkeypatch):
    import av

    c, _ = shopping
    c.app.state.settings.stt_backend = "local"
    c.app.state.settings.stt_postprocess_enabled = False
    buf = BytesIO()
    with av.open(buf, "w", format="webm") as media:
        stream = media.add_stream("libopus", rate=48000)
        stream.layout = "mono"
        t = np.arange(4800, dtype=np.float64) / 48000.0
        pcm = (np.sin(2.0 * np.pi * 440.0 * t) * 4000).astype("<i2")
        frame = av.AudioFrame(format="s16", layout="mono", samples=4800)
        frame.sample_rate = 48000
        frame.planes[0].update(pcm.tobytes())
        media.mux(stream.encode(frame))
        media.mux(stream.encode(None))

    def fake(samples, **options):
        assert 1500 <= len(samples) <= 1700
        assert options == {"language": "ko", "vad_filter": True}
        return [SimpleNamespace(text="집들이")], None

    monkeypatch.setattr(
        WhisperSTTService, "_load_model", lambda self: SimpleNamespace(transcribe=fake)
    )
    r = c.post(URL, files={"file": ("mic.webm", buf.getvalue(), "audio/webm;codecs=opus")})
    assert r.status_code == 200
    assert r.json() == {
        "success": True,
        "data": {"inputType": "VOICE", "utterance": "집들이"},
        "error": None,
    }


def _make_fake_openai_pair(stt_text: object, post_response: object):
    stt_inits: list[dict] = []
    chat_inits: list[dict] = []
    stt_calls: list[dict] = []
    chat_calls: list[dict] = []

    class _FakeSttOpenAI:
        def __init__(self, **kwargs):
            stt_inits.append(kwargs)
            self.audio = SimpleNamespace(
                transcriptions=SimpleNamespace(create=self._transcribe)
            )

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _transcribe(self, **kwargs):
            stt_calls.append(kwargs)
            if isinstance(stt_text, Exception):
                raise stt_text
            if callable(stt_text):
                return await stt_text(kwargs)
            return SimpleNamespace(text=stt_text)

    class _FakeChatOpenAI:
        def __init__(self, **kwargs):
            chat_inits.append(kwargs)
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._chat))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _chat(self, **kwargs):
            chat_calls.append(kwargs)
            if isinstance(post_response, Exception):
                raise post_response
            if callable(post_response):
                return await post_response(kwargs)
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content=post_response))]
            )

    _FakeSttOpenAI.init_calls = stt_inits
    _FakeChatOpenAI.init_calls = chat_inits
    return _FakeSttOpenAI, _FakeChatOpenAI, stt_calls, chat_calls


def test_openai_stt_and_gpt54_mini_postprocess_success(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, model="gpt-4o-mini-transcribe", postprocess=True)

    post_json = json.dumps(
        {
            "corrected_text": "집들이 4명 밀푀유나베 5만원으로 장볼게",
            "changes": [
                {"source": "밀폐유나베", "target": "밀푀유나베", "reason": "요리명 교정"}
            ],
            "needs_retry": False,
        },
        ensure_ascii=False,
    )
    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        "집들이 네명 밀폐유나베 오만 원으로 장볼게", post_json
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("voice.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json() == {
        "success": True,
        "data": {"inputType": "VOICE", "utterance": "집들이 4명 밀푀유나베 5만원으로 장볼게"},
        "error": None,
    }

    assert len(fake_stt.init_calls) == 1
    assert fake_stt.init_calls[0]["max_retries"] == 0
    assert len(fake_chat.init_calls) == 1
    assert fake_chat.init_calls[0]["max_retries"] == 0

    assert len(stt_calls) == 1
    assert stt_calls[0]["model"] == "gpt-4o-mini-transcribe"
    assert stt_calls[0]["language"] == "ko"
    assert "extra_body" not in stt_calls[0]
    assert stt_calls[0]["prompt"] == KOREAN_GROCERY_INITIAL_PROMPT
    filename, wav_bytes, content_type = stt_calls[0]["file"]
    assert filename == "audio.wav"
    assert content_type == "audio/wav"
    with wave.open(BytesIO(wav_bytes), "rb") as uploaded:
        assert uploaded.getnchannels() == 1
        assert uploaded.getsampwidth() == 2
        assert uploaded.getframerate() == 16000
        assert uploaded.getnframes() == 16000

    assert len(chat_calls) == 1
    assert chat_calls[0]["model"] == "gpt-5.4-mini"
    assert chat_calls[0]["reasoning_effort"] == "none"
    assert chat_calls[0]["response_format"] == {"type": "json_object"}
    assert chat_calls[0]["max_completion_tokens"] == 512
    assert "temperature" not in chat_calls[0]


@pytest.mark.parametrize(
    "model_name,expect_extra_body",
    [
        ("gpt-4o-mini-transcribe", False),
        ("gpt-4o-transcribe", False),
        ("whisper-1", False),
        ("gpt-transcribe", True),
        ("gpt-transcribe-2026-01-01", True),
    ],
)
def test_openai_stt_model_language_vs_extra_body_branching(
    shopping, monkeypatch, model_name, expect_extra_body
):
    c, _ = shopping
    _enable_live_openai(c, model=model_name, postprocess=False)

    fake_stt, _, stt_calls, _ = _make_fake_openai_pair("집들이 4명 장보기", "")
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)

    r = c.post(URL, files={"file": ("voice.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == "집들이 4명 장보기"
    assert fake_stt.init_calls[0]["max_retries"] == 0
    assert len(stt_calls) == 1
    assert stt_calls[0]["model"] == model_name
    assert stt_calls[0]["prompt"] == KOREAN_GROCERY_INITIAL_PROMPT
    if expect_extra_body:
        assert "language" not in stt_calls[0]
        assert stt_calls[0]["extra_body"] == {"languages": ["ko"]}
    else:
        assert stt_calls[0]["language"] == "ko"
        assert "extra_body" not in stt_calls[0]


@pytest.mark.asyncio
async def test_openai_sdk_real_client_serializes_gpt_transcribe_with_extra_body(monkeypatch):
    """Verify the installed openai==2.54.0 SDK accepts gpt-transcribe + extra_body without error."""
    captured_requests: list[tuple[str, bytes]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured_requests.append((str(request.url), request.content))
        return httpx.Response(200, json={"text": "캠핑 4명 삼겹살"})

    real_http = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    real_async_openai = AsyncOpenAI

    def _patched_async_openai(**kwargs):
        assert kwargs["max_retries"] == 0
        return real_async_openai(**kwargs, http_client=real_http)

    monkeypatch.setattr(stt_service, "AsyncOpenAI", _patched_async_openai)
    try:
        svc = OpenAISTTService(
            api_key="sk-sdk-mock-key",
            model="gpt-transcribe",
            timeout_seconds=10.0,
            llm_mode="live",
        )
        text = await svc.transcribe_audio(wav())
    finally:
        await real_http.aclose()

    assert text == "캠핑 4명 삼겹살"
    assert len(captured_requests) == 1
    url, raw_body = captured_requests[0]
    assert url.endswith("/audio/transcriptions")
    decoded = raw_body.decode("utf-8", errors="ignore")
    assert 'name="model"\r\n\r\ngpt-transcribe' in decoded
    assert 'name="language"' not in decoded
    assert 'name="languages[]"\r\n\r\nko' in decoded
    assert 'name="prompt"' in decoded


@pytest.mark.asyncio
async def test_openai_backend_allows_concurrent_requests_and_enforces_max_concurrent(
    shopping, monkeypatch
):
    c, _ = shopping
    _enable_live_openai(c, postprocess=False)
    c.app.state.settings.stt_max_concurrent = 2

    entered = 0
    two_active = asyncio.Event()
    release = asyncio.Event()

    async def slow_transcribe(audio, cfg):
        nonlocal entered
        entered += 1
        if entered >= 2:
            two_active.set()
        await release.wait()
        return "집들이 4명"

    monkeypatch.setattr(voice, "transcribe", slow_transcribe)

    audio_bytes = wav()
    headers = {"X-User-Id": "user-a", "Content-Type": "audio/wav"}
    async with AsyncClient(
        transport=ASGITransport(app=c.app), base_url="http://test"
    ) as client:
        req1 = asyncio.create_task(client.post(URL, content=audio_bytes, headers=headers))
        req2 = asyncio.create_task(client.post(URL, content=audio_bytes, headers=headers))
        await asyncio.wait_for(two_active.wait(), timeout=2.0)

        req3 = await client.post(URL, content=audio_bytes, headers=headers)
        assert req3.status_code == 503
        assert req3.json()["error"]["code"] == "SERVICE_UNAVAILABLE"

        release.set()
        res1, res2 = await asyncio.gather(req1, req2)
        assert res1.status_code == 200
        assert res2.status_code == 200
        assert res1.json()["data"]["utterance"] == "집들이 4명"
        assert res2.json()["data"]["utterance"] == "집들이 4명"

        res4 = await client.post(URL, content=audio_bytes, headers=headers)
        assert res4.status_code == 200


def test_silent_audio_blocked_before_openai_api_call(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    stt_called = False
    chat_called = False

    class _FailIfCalledStt:
        def __init__(self, **kwargs):
            nonlocal stt_called
            stt_called = True

    class _FailIfCalledChat:
        def __init__(self, **kwargs):
            nonlocal chat_called
            chat_called = True

    monkeypatch.setattr(stt_service, "AsyncOpenAI", _FailIfCalledStt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FailIfCalledChat)

    r = c.post(URL, files={"file": ("silent.wav", silent_wav(), "audio/wav")})
    assert r.status_code == 400
    assert r.json()["error"]["code"] == "NO_SPEECH"
    assert stt_called is False
    assert chat_called is False


@pytest.mark.parametrize("api_key", ["sk-real-looking-key", ""])
def test_llm_mode_mock_blocks_all_external_openai_calls(shopping, monkeypatch, api_key):
    """With LLM_MODE=mock, neither OpenAI STT nor stage-2 postprocess instantiates SDK."""
    c, _ = shopping
    c.app.state.settings.llm_mode = "mock"
    c.app.state.settings.openai_api_key = api_key
    c.app.state.settings.stt_postprocess_enabled = True

    sdk_instantiated = 0

    class _ForbiddenOpenAI:
        def __init__(self, **kwargs):
            nonlocal sdk_instantiated
            sdk_instantiated += 1

    monkeypatch.setattr(stt_service, "AsyncOpenAI", _ForbiddenOpenAI)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _ForbiddenOpenAI)

    # 1) OpenAI STT -> 503 SERVICE_UNAVAILABLE, 0 SDK calls
    c.app.state.settings.stt_backend = "openai"
    r_openai = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r_openai.status_code == 503
    assert r_openai.json()["error"]["code"] == "SERVICE_UNAVAILABLE"
    assert sdk_instantiated == 0

    # 2) Local Whisper + postprocess enabled -> skips postprocess, 200 raw transcript, 0 SDK calls
    c.app.state.settings.stt_backend = "local"
    monkeypatch.setattr(
        WhisperSTTService,
        "_load_model",
        lambda self: SimpleNamespace(
            transcribe=lambda samples, language, vad_filter: (
                [SimpleNamespace(text="캠핑 3명 삼겹살")],
                None,
            )
        ),
    )
    r_local = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r_local.status_code == 200
    assert r_local.json()["data"]["utterance"] == "캠핑 3명 삼겹살"
    assert sdk_instantiated == 0


@pytest.mark.parametrize("api_key", ["", "   ", "replace-with-local-openai-key"])
def test_missing_openai_key_behavior_for_openai_vs_local(shopping, monkeypatch, api_key):
    c, _ = shopping
    c.app.state.settings.llm_mode = "live"
    c.app.state.settings.openai_api_key = api_key
    c.app.state.settings.stt_postprocess_enabled = True

    c.app.state.settings.stt_backend = "openai"
    r_openai = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r_openai.status_code == 503
    assert r_openai.json()["error"]["code"] == "SERVICE_UNAVAILABLE"

    c.app.state.settings.stt_backend = "local"
    chat_called = False

    class _FailIfCalledChat:
        def __init__(self, **kwargs):
            nonlocal chat_called
            chat_called = True

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FailIfCalledChat)
    monkeypatch.setattr(
        WhisperSTTService,
        "_load_model",
        lambda self: SimpleNamespace(
            transcribe=lambda samples, language, vad_filter: (
                [SimpleNamespace(text="캠핑 3명 삼겹살")],
                None,
            )
        ),
    )
    r_local = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r_local.status_code == 200
    assert r_local.json()["data"]["utterance"] == "캠핑 3명 삼겹살"
    assert chat_called is False


def test_openai_stt_error_code_separation_504_vs_502(shopping, monkeypatch):
    """Stage-1 timeout -> 504 STT_TIMEOUT; network/429/5xx/bad response -> 502 STT_FAILED."""
    c, _ = shopping
    _enable_live_openai(c, postprocess=False)
    c.app.state.settings.openai_api_key = "sk-secret-do-not-leak"
    req = httpx.Request("POST", "https://api.openai.com/v1/audio/transcriptions")

    # 1) APITimeoutError -> 504 STT_TIMEOUT
    fake_timeout, _, _, _ = _make_fake_openai_pair(APITimeoutError(request=req), "")
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_timeout)
    r_timeout = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r_timeout.status_code == 504
    assert r_timeout.json()["error"]["code"] == "STT_TIMEOUT"
    assert "sk-secret-do-not-leak" not in r_timeout.text

    # 2) APIConnectionError / 429 / 5xx / invalid response -> 502 STT_FAILED
    for err_or_bad in (
        APIConnectionError(message="sk-secret-do-not-leak failed", request=req),
        RateLimitError("429", response=httpx.Response(429, request=req), body=None),
        InternalServerError("503", response=httpx.Response(503, request=req), body=None),
        lambda _kw: _return_bad_response(),
    ):
        fake_err, _, _, _ = _make_fake_openai_pair(err_or_bad, "")
        monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_err)
        r_err = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
        assert r_err.status_code == 502
        assert r_err.json()["error"]["code"] == "STT_FAILED"
        assert "sk-secret-do-not-leak" not in r_err.text


async def _return_bad_response():
    return SimpleNamespace(text=12345)


@pytest.mark.parametrize(
    "echo_or_hallucination",
    [
        KOREAN_GROCERY_INITIAL_PROMPT,
        "요리조리 한국어 장보기 음성 요청. 집들이, 캠핑, 소풍, 생일파티, 인원, 예산, 밀푀유나베, 감바스",
        "감사합니다 감사합니다 감사합니다 감사합니다",
        "시청해 주셔서 감사합니다.",
        "MBC 뉴스 이덕영입니다 MBC 뉴스 이덕영입니다 MBC 뉴스 이덕영입니다",
    ],
)
def test_openai_stt_prompt_echo_and_hallucination_return_no_speech_without_postprocess(
    shopping, monkeypatch, echo_or_hallucination
):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        echo_or_hallucination, '{"corrected_text": "should not run"}'
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 400
    assert r.json()["error"]["code"] == "NO_SPEECH"
    assert len(stt_calls) == 1
    assert len(chat_calls) == 0


@pytest.mark.parametrize(
    "valid_grocery_utterance",
    [
        "우유 한 개 계란 한 개 두부 한 개 빵 한 개",
        "밀푀유나베 감바스 김치찌개",
        "김치찌개, 잡채, 밀키트",
        "집들이 캠핑 소풍",
    ],
)
def test_openai_stt_valid_grocery_lists_not_blocked_as_echo_or_hallucination(
    shopping, monkeypatch, valid_grocery_utterance
):
    c, _ = shopping
    _enable_live_openai(c, postprocess=False)

    fake_stt, _, stt_calls, _ = _make_fake_openai_pair(valid_grocery_utterance, "")
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == valid_grocery_utterance
    assert len(stt_calls) == 1


@pytest.mark.parametrize(
    "case_name,raw_text,post_payload",
    [
        ("timeout", "집들이 4명 밀폐유나베", APITimeoutError(request=httpx.Request("POST", "https://api.openai.com"))),
        (
            "rate_limit_429",
            "집들이 4명 밀폐유나베",
            RateLimitError(
                "429",
                response=httpx.Response(429, request=httpx.Request("POST", "https://api.openai.com")),
                body=None,
            ),
        ),
        (
            "server_5xx",
            "집들이 4명 밀폐유나베",
            InternalServerError(
                "503",
                response=httpx.Response(503, request=httpx.Request("POST", "https://api.openai.com")),
                body=None,
            ),
        ),
        ("invalid_json", "집들이 4명 밀폐유나베", "{broken json"),
        (
            "guardrail_length_bloat",
            "집들이 4명",
            json.dumps(
                {"corrected_text": "집들이 4명인데 정말 거창하고 맛있는 요리들을 많이 준비해주세요 감사합니다", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_hallucinated_allergen",
            "집들이 4명 5만원으로 장볼게",
            json.dumps(
                {"corrected_text": "집들이 4명 5만원으로 장볼게 땅콩 알레르기 제외", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_dropped_allergen",
            "집들이 4명이고 새우 알레르기 있어",
            json.dumps(
                {"corrected_text": "집들이 4명이고 있어", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_gimbap_malgo_deleted",
            "김밥 말고 샌드위치",
            json.dumps(
                {"corrected_text": "샌드위치", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_allergen_dropped_despite_unrelated_malgo",
            "땅콩 알레르기 있어 간식 말고 저녁으로",
            json.dumps(
                {"corrected_text": "간식 말고 저녁으로", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_headcount_changed",
            "집들이 4명 장볼게",
            json.dumps(
                {"corrected_text": "집들이 2명 장볼게", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_budget_changed",
            "3만원으로 장볼게",
            json.dumps(
                {"corrected_text": "4만원으로 장볼게", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_polarity_flipped",
            "집에 계란 있어",
            json.dumps(
                {"corrected_text": "집에 계란 없어", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_1_allergen_polarity_swap",
            "새우 알레르기 있고 우유 알레르기 없어",
            json.dumps(
                {
                    "corrected_text": "새우 알레르기 없고 우유 알레르기 있어",
                    "changes": [],
                    "needs_retry": False,
                },
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_2_allergen_negation_flip",
            "새우 알레르기 아니야",
            json.dumps(
                {"corrected_text": "새우 알레르기야", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_3_kiwi_allergen_dropped",
            "키위 알레르기 있어",
            json.dumps(
                {"corrected_text": "알레르기 있어", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_4_possession_swap",
            "양파는 있고 당근은 없어",
            json.dumps(
                {"corrected_text": "당근은 있고 양파는 없어", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_5_shrimp_malgo_deleted",
            "새우 말고 오징어 주세요",
            json.dumps(
                {"corrected_text": "오징어 주세요", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_6_adult_child_headcount_swap",
            "성인 2명 아이 3명",
            json.dumps(
                {"corrected_text": "성인 3명 아이 2명", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_7_budget_bakke_mutated",
            "예산 3만원밖에 없어",
            json.dumps(
                {"corrected_text": "예산 5만원밖에 없어", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_8_budget_iha_to_isang",
            "3만원 이하",
            json.dumps(
                {"corrected_text": "3만원 이상", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_8b_budget_miman_to_chogwa",
            "3만원 미만",
            json.dumps(
                {"corrected_text": "3만원 초과", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_nogo_8c_budget_inae_to_isang",
            "3만원 이내",
            json.dumps(
                {"corrected_text": "3만원 이상", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_1_negation_mot_spaced",
            "새우 못 먹어요",
            json.dumps(
                {"corrected_text": "새우 먹어요", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_2_negation_an_spaced",
            "새우 안 넣어줘",
            json.dumps(
                {"corrected_text": "새우 넣어줘", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_3_bare_number_swap",
            "어른 2 아이 3",
            json.dumps(
                {"corrected_text": "어른 3 아이 2", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_4_bare_number_dropped",
            "인원 4",
            json.dumps(
                {"corrected_text": "인원", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_5_negation_mot_attached",
            "새우 못먹어요",
            json.dumps(
                {"corrected_text": "새우 먹어요", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck_6_compound_korean_budget",
            "예산 삼만 오백원",
            json.dumps(
                {"corrected_text": "예산 사만 오백원", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck2_1_standalone_numeral_swap",
            "어른 둘 아이 셋",
            json.dumps(
                {"corrected_text": "어른 셋 아이 둘", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck2_2_honorific_bun_swap",
            "어른 두 분 아이 세 분",
            json.dumps(
                {"corrected_text": "어른 세 분 아이 두 분", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck2_3_standalone_numeral_dropped",
            "집들이 인원 넷",
            json.dumps(
                {"corrected_text": "집들이 인원", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck2_4_standalone_partial_dropped",
            "성인 둘 아이 셋",
            json.dumps(
                {"corrected_text": "성인 아이 셋", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_recheck2_5_classifier_gae_swap",
            "양파 두 개 당근 세 개",
            json.dumps(
                {"corrected_text": "양파 세 개 당근 두 개", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_pr353_fruit_bae_not_exclude",
            "사과랑 배 주세요",
            json.dumps(
                {"corrected_text": "사과랑 빼주세요", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
        (
            "guardrail_pr353_two_digit_headcount_changed",
            "이십 명 장볼게",
            json.dumps(
                {"corrected_text": "30명 장볼게", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            ),
        ),
    ],
)
def test_postprocess_failures_fallback_to_raw_transcript(
    shopping, monkeypatch, case_name, raw_text, post_payload
):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    fake_stt, fake_chat, _, _ = _make_fake_openai_pair(raw_text, post_payload)
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200, case_name
    assert r.json()["data"]["utterance"] == raw_text


def test_regression_issue_06_allergy_typo_passes_guardrail(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    post_json = json.dumps(
        {
            "corrected_text": "한 명이 땅콩 알레르기 있대",
            "changes": [{"source": "알레르지", "target": "알레르기", "reason": "STT 발음 오인식"}],
            "needs_retry": False,
        },
        ensure_ascii=False,
    )
    fake_stt, fake_chat, _, _ = _make_fake_openai_pair("한 명이 땅콩 알레르지 있대", post_json)
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == "한 명이 땅콩 알레르기 있대"


def test_self_cancellation_allergen_and_headcount_pass_guardrail(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    for raw, corrected in (
        ("새우 알러지 아 새우는 괜찮고 게 알러지", "게 알레르기"),
        ("세 명 아니 네 명 장볼게", "4명 장볼게"),
        ("고수도 배 줘", "고수도 빼줘"),
        ("넷이서 삼만원으로 장볼게", "4명 3만원으로 장볼게"),
        ("새우 못먹어요", "새우 못 먹어요"),
        ("예산 삼만 오백원", "예산 3만 500원"),
        ("예산 삼만 오백원", "예산 30,500원"),
        ("어른 둘 아이 셋", "어른 2명 아이 3명"),
        ("어른 두 분 아이 세 분", "어른 2분 아이 3분"),
        ("양파 두 개 당근 세 개", "양파 2개 당근 3개"),
        ("집들이 인원 넷", "집들이 인원 4명"),
        ("어른 둘 아니 셋", "어른 셋"),
        ("어른 둘 아니 셋", "어른 3명"),
        ("양파 두 개 아니 세 개", "양파 세 개"),
        ("양파 두 개 아니 세 개", "양파 3개"),
        ("예산 한 삼만원 정도로", "예산 한 3만원 정도로"),
        ("이십 명 장볼게", "20명 장볼게"),
        ("삼십 명 장볼게", "30명 장볼게"),
    ):
        post_json = json.dumps(
            {"corrected_text": corrected, "changes": [], "needs_retry": False},
            ensure_ascii=False,
        )
        fake_stt, fake_chat, _, _ = _make_fake_openai_pair(raw, post_json)
        monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
        monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

        r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
        assert r.status_code == 200
        assert r.json()["data"]["utterance"] == corrected


def test_postprocess_disabled_skips_llm_call(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=False)

    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        "집들이 사민분 밀폐유나베", '{"corrected_text": "should not run"}'
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == "집들이 사민분 밀폐유나베"
    assert len(stt_calls) == 1
    assert len(chat_calls) == 0


def test_natural_speech_with_fillers_not_filtered_as_hallucination(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    raw_with_fillers = (
        "어 집들이 하는데 어 네 명이고 어 5만원으로 어 밀폐유나베 만들고 싶어"
    )
    cleaned = "집들이 하는데 4명이고 5만원으로 밀푀유나베 만들고 싶어"
    post_json = json.dumps(
        {"corrected_text": cleaned, "changes": [], "needs_retry": False},
        ensure_ascii=False,
    )
    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        raw_with_fillers, post_json
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == cleaned
    assert len(stt_calls) == 1
    assert len(chat_calls) == 1


def test_stage1_timeout_returns_504_stt_timeout(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)
    c.app.state.settings.stt_timeout_seconds = 0.08

    async def hanging_stt(_kw):
        await asyncio.sleep(0.5)
        return SimpleNamespace(text="늦은 응답")

    fake_stt, fake_chat, _, chat_calls = _make_fake_openai_pair(
        hanging_stt, '{"corrected_text": "unused"}'
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 504
    assert r.json()["error"]["code"] == "STT_TIMEOUT"
    assert len(chat_calls) == 0


def test_stage2_exceeding_total_deadline_returns_200_with_stage1_raw_text(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)
    c.app.state.settings.stt_timeout_seconds = 0.20
    c.app.state.settings.stt_postprocess_timeout_seconds = 3.5

    async def slow_stage1(_kw):
        await asyncio.sleep(0.10)
        return SimpleNamespace(text="집들이 4명 밀폐유나베")

    async def slow_stage2(_kw):
        await asyncio.sleep(0.50)
        return SimpleNamespace(
            choices=[SimpleNamespace(message=SimpleNamespace(content='{"corrected_text": "late"}'))]
        )

    fake_stt, fake_chat, _, chat_calls = _make_fake_openai_pair(slow_stage1, slow_stage2)
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"]["utterance"] == "집들이 4명 밀폐유나베"
    assert len(chat_calls) == 1


def test_oversized_raw_transcript_skips_postprocess_and_returns_413(shopping, monkeypatch):
    c, _ = shopping
    _enable_live_openai(c, postprocess=True)

    oversized = " ".join(f"요리재료{i}" for i in range(400))
    assert len(oversized) > 2000

    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        oversized, '{"corrected_text": "short"}'
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "TRANSCRIPT_TOO_LONG"
    assert len(stt_calls) == 1
    assert len(chat_calls) == 0


def test_local_whisper_baseline_with_live_postprocess_runs_both_stages(shopping, monkeypatch):
    c, _ = shopping
    c.app.state.settings.llm_mode = "live"
    c.app.state.settings.stt_backend = "local"
    c.app.state.settings.openai_api_key = "sk-test-openai-key"
    c.app.state.settings.stt_postprocess_enabled = True

    monkeypatch.setattr(
        WhisperSTTService,
        "_load_model",
        lambda self: SimpleNamespace(
            transcribe=lambda samples, language, vad_filter: (
                [SimpleNamespace(text="캠핑 사민분 밀폐유나베 땅콩 알레르지")],
                None,
            )
        ),
    )
    post_json = json.dumps(
        {
            "corrected_text": "캠핑 3인분 밀푀유나베 땅콩 알레르기",
            "changes": [],
            "needs_retry": False,
        },
        ensure_ascii=False,
    )
    _, fake_chat, _, chat_calls = _make_fake_openai_pair("", post_json)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    r = c.post(URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert r.status_code == 200
    assert r.json()["data"] == {
        "inputType": "VOICE",
        "utterance": "캠핑 3인분 밀푀유나베 땅콩 알레르기",
    }
    assert len(chat_calls) == 1
    assert chat_calls[0]["model"] == "gpt-5.4-mini"
