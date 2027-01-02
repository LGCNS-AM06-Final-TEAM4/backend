"""Backend speech input for S-05. No request or file is persisted here."""

import asyncio
import inspect
import logging
from functools import lru_cache
from threading import Lock
from time import monotonic
from typing import Literal

from fastapi import APIRouter, Request
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel
from python_multipart.exceptions import MultipartParseError
from starlette.datastructures import UploadFile
from starlette.formparsers import MultiPartException, MultiPartParser

from app.api.common import Problem, exceeds_declared_content_length, ok
from app.api.shopping import DB, Config, User, _check_not_withdrawn_and_release
from app.core.metrics import record_ai_fallback
from app.schemas.openapi import error_response
from app.services.stt_postprocess import postprocess_transcript
from app.services.stt_service import (
    AudioTooLong,
    InvalidAudio,
    OpenAISTTService,
    SilentAudio,
    STTFailedError,
    STTTimeoutError,
    STTUnavailableError,
    WhisperSTTService,
    decode_and_check_audio,
)

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI Shopping"])
MAX_BYTES = 8 * 1024 * 1024
AUDIO = ("audio/wav", "audio/x-wav", "audio/webm", "audio/mpeg", "audio/mp4", "audio/ogg")
FORM = "multipart/form-data"
busy = Lock()


class _ConcurrencyGate:
    """Non-blocking slot counter supporting dynamic max_concurrent limits."""

    def __init__(self) -> None:
        self._lock = Lock()
        self._active = 0

    def try_acquire(self, limit: int) -> bool:
        with self._lock:
            if self._active >= limit:
                return False
            self._active += 1
            return True

    def release(self) -> None:
        with self._lock:
            if self._active > 0:
                self._active -= 1


openai_gate = _ConcurrencyGate()


class Transcript(BaseModel):
    inputType: Literal["VOICE"]
    utterance: str


class VoiceResponse(BaseModel):
    success: Literal[True]
    data: Transcript
    error: None


BINARY = {"type": "string", "format": "binary"}
CONTENT = {
    FORM: {
        "schema": {
            "type": "object",
            "required": ["file"],
            "properties": {
                "file": {
                    "type": "string",
                    "format": "binary",
                    "description": (
                        "전사할 음성 파일 (audio/wav, audio/webm, audio/mpeg, audio/mp4, "
                        "audio/ogg 지원, 최대 8 MiB / 60초)"
                    ),
                }
            },
        }
    },
    **{mime: {"schema": BINARY} for mime in AUDIO},
}


@lru_cache(maxsize=1)
def stt(model, device, compute):
    return WhisperSTTService(model, device, compute)


async def _transcribe_stage1(audio: bytes, cfg, stage1_timeout: float) -> str:
    if cfg.stt_backend == "local":
        service = stt(cfg.whisper_model_size, cfg.whisper_device, cfg.whisper_compute_type)
        return (await run_in_threadpool(service.transcribe_audio, audio)).strip()
    samples = await run_in_threadpool(decode_and_check_audio, audio)
    service = OpenAISTTService(
        api_key=cfg.openai_api_key,
        model=cfg.resolved_stt_model,
        timeout_seconds=stage1_timeout,
        llm_mode=cfg.llm_mode,
    )
    return (await service.transcribe_samples(samples)).strip()


async def _postprocess_stage2(raw_text: str, cfg, deadline: float) -> str:
    if not raw_text or len(raw_text) > 2000 or not cfg.stt_postprocess_enabled:
        return raw_text
    remaining = deadline - monotonic()
    if remaining <= 0:
        logger.warning(
            "stt_postprocess_fallback reason=budget_exhausted model=%s",
            cfg.resolved_stt_postprocess_model,
        )
        return raw_text
    post_timeout = min(float(cfg.stt_postprocess_timeout_seconds), remaining)
    post = await postprocess_transcript(
        raw_text,
        cfg,
        timeout_seconds_override=post_timeout,
    )
    return post.corrected_text.strip()


async def transcribe(audio: bytes, cfg) -> str:
    deadline = monotonic() + float(cfg.stt_timeout_seconds)
    raw_text = await _transcribe_stage1(audio, cfg, float(cfg.stt_timeout_seconds))
    return await _postprocess_stage2(raw_text, cfg, deadline)


_DEFAULT_TRANSCRIBE = transcribe


async def _run_custom_transcribe(audio: bytes, cfg) -> str:
    if inspect.iscoroutinefunction(transcribe):
        return await transcribe(audio, cfg)
    result = await run_in_threadpool(transcribe, audio, cfg)
    if inspect.isawaitable(result):
        return await result
    return result


def media(value):
    return (value or "").partition(";")[0].strip().lower()


async def read_audio(request: Request):
    mime = media(request.headers.get("content-type"))
    if mime not in (*AUDIO, FORM):
        raise Problem(415, "UNSUPPORTED_MEDIA_TYPE")
    limit = MAX_BYTES + (65536 if mime == FORM else 0)
    if exceeds_declared_content_length(request.scope.get("headers", ()), limit):
        raise Problem(413, "AUDIO_TOO_LARGE")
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


def _attach_release(task: asyncio.Task, release_slot) -> None:
    def release(done: asyncio.Task) -> None:
        release_slot()
        if not done.cancelled():
            done.exception()

    task.add_done_callback(release)


async def _run_pipeline_with_slot(audio: bytes, cfg, release_slot) -> str:
    """Track stage-1 and stage-2 deadlines separately; stage-2 timeout returns stage-1 raw text."""
    total_timeout = float(cfg.stt_timeout_seconds)
    if transcribe is not _DEFAULT_TRANSCRIBE:
        try:
            task = asyncio.create_task(_run_custom_transcribe(audio, cfg))
        except Exception:
            release_slot()
            raise
        _attach_release(task, release_slot)
        return (await asyncio.wait_for(asyncio.shield(task), timeout=total_timeout)).strip()

    deadline = monotonic() + total_timeout
    try:
        stage1_task = asyncio.create_task(_transcribe_stage1(audio, cfg, total_timeout))
    except Exception:
        release_slot()
        raise

    try:
        raw_text = (
            await asyncio.wait_for(
                asyncio.shield(stage1_task),
                timeout=max(0.0, deadline - monotonic()),
            )
        ).strip()
    except BaseException:
        # Keep the slot until stage-1 actually finishes, including after a timeout.
        _attach_release(stage1_task, release_slot)
        raise

    if not raw_text or len(raw_text) > 2000 or not cfg.stt_postprocess_enabled:
        release_slot()
        return raw_text

    remaining = deadline - monotonic()
    if remaining <= 0:
        logger.warning(
            "stt_postprocess_fallback reason=budget_exhausted model=%s",
            cfg.resolved_stt_postprocess_model,
        )
        record_ai_fallback("stt_postprocess", "budget_exhausted")
        release_slot()
        return raw_text

    post_timeout = min(float(cfg.stt_postprocess_timeout_seconds), remaining)
    try:
        stage2_task = asyncio.create_task(
            postprocess_transcript(raw_text, cfg, timeout_seconds_override=post_timeout)
        )
    except Exception:
        release_slot()
        raise
    _attach_release(stage2_task, release_slot)
    try:
        post = await asyncio.wait_for(asyncio.shield(stage2_task), timeout=post_timeout)
    except TimeoutError:
        # Counted here and not in the task, which may still get its answer a moment later.
        record_ai_fallback("stt_postprocess", "timeout")
        logger.warning(
            "stt_postprocess_fallback reason=deadline_timeout model=%s",
            cfg.resolved_stt_postprocess_model,
        )
        return raw_text
    if post.status == "GUARDRAIL_FALLBACK":
        record_ai_fallback("stt_postprocess", "guardrail")
    elif post.status == "FALLBACK":
        record_ai_fallback("stt_postprocess", post.reason or "unknown")
    return post.corrected_text.strip()


@router.post(
    "/transcriptions",
    response_model=VoiceResponse,
    summary="STT 음성 파일 텍스트 전사",
    description=(
        "음성 파일(`multipart/form-data` `file` 필드 또는 raw `audio/*` 바이너리)을 받아 "
        "CMB-001 입력용 한국어 발화 원문(`utterance`)으로 전사합니다. 최대 8 MiB / 60초까지 지원합니다."
    ),
    openapi_extra={"requestBody": {"required": True, "content": CONTENT}},
    responses={
        400: error_response(
            "빈 녹음, 손상된 오디오 또는 음성이 감지되지 않음",
            "INVALID_AUDIO",
            "invalid audio",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        413: error_response(
            "파일 크기(8 MiB), 길이(60초) 또는 전사 결과(2,000자) 초과",
            "AUDIO_TOO_LARGE",
            "audio too large",
        ),
        415: error_response(
            "지원하지 않는 오디오 MIME 타입",
            "UNSUPPORTED_MEDIA_TYPE",
            "unsupported media type",
        ),
        502: error_response("음성 전사 처리 실패", "STT_FAILED", "stt failed"),
        503: error_response(
            "STT 비활성화, 모델 미준비 또는 동시 요청 한도 초과",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
        504: error_response("음성 전사 시간 초과", "STT_TIMEOUT", "stt timeout"),
    },
)
async def voice(request: Request, user: User, cfg: Config, db: DB):
    """음성 파일 하나를 받아 CMB-001 입력용 원문을 반환합니다."""
    await run_in_threadpool(_check_not_withdrawn_and_release, db, user)
    if not cfg.stt_enabled:
        raise Problem(503, "SERVICE_UNAVAILABLE")
    audio = await read_audio(request)
    if cfg.stt_backend == "local":
        if not busy.acquire(blocking=False):
            raise Problem(503, "SERVICE_UNAVAILABLE")
        release_slot = busy.release
    else:
        if not openai_gate.try_acquire(cfg.stt_max_concurrent):
            raise Problem(503, "SERVICE_UNAVAILABLE")
        release_slot = openai_gate.release

    try:
        text = await _run_pipeline_with_slot(audio, cfg, release_slot)
    except (TimeoutError, STTTimeoutError):
        raise Problem(504, "STT_TIMEOUT") from None
    except STTUnavailableError:
        raise Problem(503, "SERVICE_UNAVAILABLE") from None
    except STTFailedError:
        raise Problem(502, "STT_FAILED") from None
    except AudioTooLong:
        raise Problem(413, "AUDIO_TOO_LONG") from None
    except InvalidAudio:
        raise Problem(400, "INVALID_AUDIO") from None
    except SilentAudio:
        raise Problem(400, "NO_SPEECH") from None
    except (ValueError, RuntimeError, OSError, ImportError):
        raise Problem(502, "STT_FAILED") from None
    if not text:
        raise Problem(400, "NO_SPEECH")
    if len(text) > 2000:
        raise Problem(413, "TRANSCRIPT_TOO_LONG")
    return ok({"inputType": "VOICE", "utterance": text})
