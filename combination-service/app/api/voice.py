from functools import lru_cache
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Lock

from fastapi import APIRouter, Request
from fastapi.concurrency import run_in_threadpool

from app.api.common import Problem, ok
from app.api.shopping import Config, User
from app.services.stt_service import WhisperSTTService

router = APIRouter(prefix="/api/v1/ai-shopping")
MAX_BYTES = 8 * 1024 * 1024
AUDIO = {"audio/wav", "audio/webm", "audio/mpeg", "audio/mp4", "audio/ogg"}
busy = Lock()


@lru_cache(maxsize=1)
def stt():
    return WhisperSTTService()


def transcribe(audio):
    with TemporaryDirectory() as tmp:
        path = Path(tmp) / "speech"
        path.write_bytes(audio)
        return stt().transcribe_file(path)


@router.post("/transcriptions")
async def voice(request: Request, user: User, cfg: Config):
    if not cfg.stt_enabled:
        raise Problem(503, "SERVICE_UNAVAILABLE")
    if request.headers.get("content-type", "").split(";")[0].lower() not in AUDIO:
        raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
    if not busy.acquire(blocking=False):
        raise Problem(503, "SERVICE_UNAVAILABLE")
    try:
        audio = bytearray()
        async for chunk in request.stream():
            if len(audio) + len(chunk) > MAX_BYTES:
                raise Problem(413, "AUDIO_TOO_LARGE")
            audio.extend(chunk)
        if not audio:
            raise Problem(400, "VALIDATION_ERROR")
        try:
            text = await run_in_threadpool(transcribe, audio)
        except (ValueError, RuntimeError, OSError, ImportError):
            raise Problem(502, "STT_FAILED") from None
        if not text.strip():
            raise Problem(502, "STT_FAILED")
        return ok({"inputType": "VOICE", "utterance": text})
    finally:
        busy.release()
