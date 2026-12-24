"""Backend speech input for S-05. No request or file is persisted here."""

import asyncio
from functools import lru_cache
from threading import Lock
from typing import Literal

from fastapi import APIRouter, Request
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel
from python_multipart.exceptions import MultipartParseError
from starlette.datastructures import UploadFile
from starlette.formparsers import MultiPartException, MultiPartParser

from app.api.common import Problem, ok
from app.api.shopping import Config, User
from app.services.stt_service import AudioTooLong, InvalidAudio, WhisperSTTService

router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI shopping"])
MAX_BYTES = 8 * 1024 * 1024
AUDIO = ("audio/wav", "audio/x-wav", "audio/webm", "audio/mpeg", "audio/mp4", "audio/ogg")
FORM = "multipart/form-data"
busy = Lock()


class Transcript(BaseModel):
    inputType: Literal["VOICE"]
    utterance: str


class VoiceResponse(BaseModel):
    success: Literal[True]
    data: Transcript
    error: None


BINARY = {"type": "string", "format": "binary"}
CONTENT = {mime: {"schema": BINARY} for mime in AUDIO}
CONTENT[FORM] = {"schema": {"type": "object", "required": ["file"], "properties": {"file": BINARY}}}


@lru_cache(maxsize=1)
def stt(model, device, compute):
    return WhisperSTTService(model, device, compute)


def transcribe(audio, cfg):
    service = stt(cfg.whisper_model_size, cfg.whisper_device, cfg.whisper_compute_type)
    return service.transcribe_audio(audio)


def media(value):
    return (value or "").partition(";")[0].strip().lower()


async def read_audio(request: Request):
    mime = media(request.headers.get("content-type"))
    if mime not in (*AUDIO, FORM):
        raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
    limit = MAX_BYTES + (65536 if mime == FORM else 0)
    data = bytearray()
    async for chunk in request.stream():
        if len(data) + len(chunk) > limit:
            raise Problem(413, "AUDIO_TOO_LARGE")
        data.extend(chunk)
    if not data:
        raise Problem(400, "VALIDATION_ERROR")
    if mime != FORM:
        return bytes(data)

    async def chunks():
        yield bytes(data)

    try:
        form = await MultiPartParser(request.headers, chunks(), max_files=1, max_fields=0).parse()
    except (MultiPartException, MultipartParseError, ValueError, KeyError):
        raise Problem(400, "VALIDATION_ERROR") from None
    try:
        file = form.get("file")
        if not isinstance(file, UploadFile) or not file.size:
            raise Problem(400, "VALIDATION_ERROR")
        if file.size > MAX_BYTES:
            raise Problem(413, "AUDIO_TOO_LARGE")
        if media(file.content_type) not in AUDIO:
            raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
        return await file.read()
    finally:
        await form.close()


@router.post(
    "/transcriptions",
    response_model=VoiceResponse,
    openapi_extra={"requestBody": {"required": True, "content": CONTENT}},
    responses={
        400: {"description": "Invalid or empty recording"},
        401: {"description": "Login required"},
        413: {"description": "Recording exceeds 8 MiB or 60 seconds"},
        415: {"description": "Unsupported audio type"},
        502: {"description": "Transcription failed"},
        503: {"description": "Model disabled or busy"},
        504: {"description": "Transcription timeout"},
    },
)
async def voice(request: Request, user: User, cfg: Config):
    """음성 파일 하나를 받아 CMB-001 입력용 원문을 반환합니다."""
    if not cfg.stt_enabled:
        raise Problem(503, "SERVICE_UNAVAILABLE")
    audio = await read_audio(request)
    if not busy.acquire(blocking=False):
        raise Problem(503, "SERVICE_UNAVAILABLE")
    # Keep the slot until inference actually finishes, including after a client timeout.
    task = asyncio.create_task(run_in_threadpool(transcribe, audio, cfg))

    def release(done):
        busy.release()
        if not done.cancelled():
            done.exception()

    task.add_done_callback(release)
    try:
        text = (
            await asyncio.wait_for(asyncio.shield(task), timeout=cfg.stt_timeout_seconds)
        ).strip()
    except TimeoutError:
        raise Problem(504, "STT_TIMEOUT") from None
    except AudioTooLong:
        raise Problem(413, "AUDIO_TOO_LONG") from None
    except InvalidAudio:
        raise Problem(400, "INVALID_AUDIO") from None
    except (ValueError, RuntimeError, OSError, ImportError):
        raise Problem(502, "STT_FAILED") from None
    if not text:
        raise Problem(400, "NO_SPEECH")
    if len(text) > 2000:
        raise Problem(413, "TRANSCRIPT_TOO_LONG")
    return ok({"inputType": "VOICE", "utterance": text})
