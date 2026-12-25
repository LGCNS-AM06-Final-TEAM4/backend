import wave
from io import BytesIO
from types import SimpleNamespace

import pytest

from app.api import voice
from app.services.stt_service import WhisperSTTService

URL = "/api/v1/ai-shopping/transcriptions"


def wav(seconds=1):
    data = BytesIO()
    with wave.open(data, "wb") as w:
        w.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        w.writeframes(bytes(16000 * seconds))
    return data.getvalue()


def test_form_to_conditions(shopping, monkeypatch):
    c, _ = shopping

    def fake(samples, language, vad_filter):
        assert language == "ko" and vad_filter and len(samples) == 16000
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
    buf = BytesIO()
    with av.open(buf, "w", format="webm") as media:
        stream = media.add_stream("libopus", rate=48000)
        stream.layout = "mono"
        frame = av.AudioFrame(format="s16", layout="mono", samples=4800)
        frame.sample_rate = 48000
        frame.planes[0].update(bytes(frame.planes[0].buffer_size))
        media.mux(stream.encode(frame))
        media.mux(stream.encode(None))

    def fake(samples, **options):
        assert 1500 <= len(samples) <= 1700
        return [SimpleNamespace(text="집들이")], None

    monkeypatch.setattr(
        WhisperSTTService, "_load_model", lambda self: SimpleNamespace(transcribe=fake)
    )
    r = c.post(URL, files={"file": ("mic.webm", buf.getvalue(), "audio/webm;codecs=opus")})
    assert r.status_code == 200
