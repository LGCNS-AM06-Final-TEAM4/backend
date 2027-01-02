"""Speech-to-text decoding and dual-backend transcription (OpenAI / local faster-whisper)."""

from __future__ import annotations

import asyncio
import logging
import math
import re
import wave
from io import BytesIO
from pathlib import Path
from typing import Any

import av
import numpy as np
from av.error import FFmpegError
from openai import APITimeoutError, AsyncOpenAI, OpenAIError

from app.core.config import get_settings
from app.core.metrics import ai_call
from app.services.stt_postprocess import has_valid_openai_api_key

logger = logging.getLogger(__name__)

SAMPLE_RATE = 16000
_MIN_AUDIO_RMS = 0.0008

# Safe general grocery domain vocabulary only — no specific allergen ingredients or numeric budgets.
KOREAN_GROCERY_INITIAL_PROMPT = (
    "요리조리 한국어 장보기 음성 요청. 집들이, 캠핑, 소풍, 생일파티, 인원, 예산, "
    "밀푀유나베, 감바스, 김치찌개, 잡채, 밀키트, 알레르기, 제외 재료."
)

_TOKEN_RE = re.compile(r"[가-힣A-Za-z0-9]+")
_PROMPT_TOKENS = tuple(_TOKEN_RE.findall(KOREAN_GROCERY_INITIAL_PROMPT))
_PROMPT_TOKEN_SET = frozenset(_PROMPT_TOKENS)
_PROMPT_JOINED = " ".join(_PROMPT_TOKENS)
_FILLER_TOKENS = frozenset({"어", "음", "아", "그", "좀", "저"})
_BOILERPLATE_HALLUCINATION_RE = re.compile(
    r"^(?:영상\s*)?(?:시청해\s*주셔서\s*감사합니다|구독과\s*좋아요(?:\s*부탁드립니다)?|"
    r"MBC\s*뉴스(?:\s*[가-힣]+입니다)?|자막\s*제공(?:\s*배달의민족)?|"
    r"다음\s*영상에서\s*만나요)[.!\s]*$",
    re.IGNORECASE,
)


class AudioTooLong(ValueError):
    pass


class InvalidAudio(ValueError):
    pass


class SilentAudio(ValueError):
    pass


class STTTimeoutError(TimeoutError):
    pass


class STTUnavailableError(Exception):
    pass


class STTFailedError(Exception):
    pass


def decode_recording(audio: bytes) -> np.ndarray:
    """Decode at most one minute of 16kHz mono float32 PCM before invoking any STT backend."""
    limit = SAMPLE_RATE * 60
    samples = np.empty(limit, dtype=np.float32)
    size = 0

    def append(frame):
        nonlocal size
        if size + frame.samples > limit:
            raise AudioTooLong
        samples[size : size + frame.samples] = frame.to_ndarray().reshape(-1)
        size += frame.samples

    try:
        with av.open(
            BytesIO(audio),
            options={
                "format_whitelist": "wav,matroska,webm,mp3,mov,mp4,m4a,3gp,3g2,mj2,ogg",
                "protocol_whitelist": "pipe",
            },
        ) as source:
            if not source.streams.audio:
                raise InvalidAudio
            converter = av.AudioResampler(format="flt", layout="mono", rate=SAMPLE_RATE)
            for frame in source.decode(audio=0):
                for part in converter.resample(frame):
                    append(part)
            for part in converter.resample(None):
                append(part)
    except (FFmpegError, EOFError, OverflowError) as exc:
        raise InvalidAudio from exc
    if not size or not np.isfinite(samples[:size]).all():
        raise InvalidAudio
    return samples[:size]


def compute_audio_rms(samples: np.ndarray) -> float:
    """Compute root-mean-square energy of normalized float32 PCM samples."""
    if len(samples) == 0:
        return 0.0
    return float(np.sqrt(np.mean(np.square(samples, dtype=np.float64))))


def ensure_audible(samples: np.ndarray) -> np.ndarray:
    """Reject silent/near-silent recordings before calling OpenAI STT."""
    if compute_audio_rms(samples) < _MIN_AUDIO_RMS:
        raise SilentAudio("Audio RMS is below speech threshold")
    return samples


def decode_and_check_audio(audio: bytes) -> np.ndarray:
    """Decode recording to 16kHz mono float32 PCM and block silence early (OpenAI path)."""
    return ensure_audible(decode_recording(audio))


def pcm_float32_to_wav_bytes(samples: np.ndarray, sample_rate: int = SAMPLE_RATE) -> bytes:
    """Encode 16kHz mono float32 PCM samples into in-memory 16-bit PCM WAV bytes."""
    clipped = np.clip(samples, -1.0, 1.0)
    pcm16 = (clipped * 32767.0).astype("<i2")
    buf = BytesIO()
    with wave.open(buf, "wb") as wav_file:
        wav_file.setnchannels(1)
        wav_file.setsampwidth(2)
        wav_file.setframerate(sample_rate)
        wav_file.writeframes(pcm16.tobytes())
    return buf.getvalue()


def is_prompt_echo(text: str, prompt: str = KOREAN_GROCERY_INITIAL_PROMPT) -> bool:
    """Detect when OpenAI STT echoes the full or majority (>=60% & >=6 tokens) initial prompt."""
    tokens = _TOKEN_RE.findall(text)
    if not tokens:
        return False
    prompt_tokens = (
        _PROMPT_TOKENS
        if prompt == KOREAN_GROCERY_INITIAL_PROMPT
        else tuple(_TOKEN_RE.findall(prompt))
    )
    prompt_set = (
        _PROMPT_TOKEN_SET
        if prompt == KOREAN_GROCERY_INITIAL_PROMPT
        else frozenset(prompt_tokens)
    )
    prompt_joined = (
        _PROMPT_JOINED
        if prompt == KOREAN_GROCERY_INITIAL_PROMPT
        else " ".join(prompt_tokens)
    )
    joined = " ".join(tokens)
    if joined == prompt_joined:
        return True
    min_echo_tokens = max(6, math.ceil(len(prompt_tokens) * 0.60))
    if len(tokens) >= min_echo_tokens and f" {joined} " in f" {prompt_joined} ":
        return True
    if len(tokens) >= min_echo_tokens:
        overlap = sum(1 for tok in tokens if tok in prompt_set)
        if overlap >= min_echo_tokens and (overlap / len(tokens)) >= 0.80:
            return True
    return False


def is_stt_hallucination(text: str) -> bool:
    """Detect adjacent consecutive word/phrase repetition loops or boilerplate hallucinations."""
    cleaned = text.strip()
    if not cleaned:
        return False
    if _BOILERPLATE_HALLUCINATION_RE.fullmatch(cleaned):
        return True
    tokens = _TOKEN_RE.findall(cleaned)
    total = len(tokens)
    if total < 4:
        return False
    # 1) Same word repeated >=4 times consecutively (immediately adjacent).
    run = 1
    for idx in range(1, total):
        if tokens[idx] == tokens[idx - 1]:
            run += 1
            if run >= 4:
                return True
        else:
            run = 1
    # 2) Same multi-word phrase (2..4 tokens) repeated >=3 times consecutively back-to-back.
    for phrase_len in (2, 3, 4):
        if total < phrase_len * 3:
            continue
        for start in range(total - phrase_len * 3 + 1):
            phrase = tokens[start : start + phrase_len]
            if (
                tokens[start + phrase_len : start + phrase_len * 2] == phrase
                and tokens[start + phrase_len * 2 : start + phrase_len * 3] == phrase
            ):
                return True
    return False


# Backwards-compatible alias.
is_whisper_hallucination = is_stt_hallucination


def _uses_languages_extra_body(model: str) -> bool:
    normalized = model.strip().lower()
    return normalized == "gpt-transcribe" or normalized.startswith("gpt-transcribe-")


class OpenAISTTService:
    """OpenAI Audio Transcriptions API backend (default: gpt-4o-mini-transcribe)."""

    def __init__(
        self,
        api_key: str,
        model: str = "gpt-4o-mini-transcribe",
        timeout_seconds: float = 30.0,
        *,
        llm_mode: str = "live",
    ) -> None:
        self._api_key = api_key
        self._model = (model or "").strip() or "gpt-4o-mini-transcribe"
        self._timeout_seconds = float(timeout_seconds)
        self._llm_mode = (llm_mode or "mock").strip().lower()

    async def transcribe_samples(self, samples: np.ndarray) -> str:
        ensure_audible(samples)
        if self._llm_mode == "mock":
            logger.warning("stt_openai_unavailable reason=llm_mode_mock")
            raise STTUnavailableError("OpenAI STT is disabled when LLM_MODE=mock")
        if not has_valid_openai_api_key(self._api_key):
            logger.warning("stt_openai_unavailable reason=missing_openai_api_key")
            raise STTUnavailableError("OPENAI_API_KEY is not configured")

        wav_bytes = pcm_float32_to_wav_bytes(samples)
        create_kwargs: dict[str, Any] = {
            "model": self._model,
            "file": ("audio.wav", wav_bytes, "audio/wav"),
            "prompt": KOREAN_GROCERY_INITIAL_PROMPT,
        }
        if _uses_languages_extra_body(self._model):
            create_kwargs["extra_body"] = {"languages": ["ko"]}
        else:
            create_kwargs["language"] = "ko"
        try:
            with ai_call("stt"):
                async with AsyncOpenAI(
                    api_key=self._api_key.strip(),
                    timeout=self._timeout_seconds,
                    max_retries=0,
                ) as client:
                    response = await asyncio.wait_for(
                        client.audio.transcriptions.create(**create_kwargs),
                        timeout=self._timeout_seconds,
                    )
        except (APITimeoutError, TimeoutError) as exc:
            logger.warning(
                "stt_openai_timeout model=%s error_type=%s",
                self._model,
                type(exc).__name__,
            )
            raise STTTimeoutError("OpenAI STT timed out") from None
        except OpenAIError as exc:
            logger.warning(
                "stt_openai_error model=%s error_type=%s status_code=%s",
                self._model,
                type(exc).__name__,
                getattr(exc, "status_code", None),
            )
            raise STTFailedError("OpenAI STT request failed") from None

        if isinstance(response, str):
            raw_text = response
        elif hasattr(response, "text") and isinstance(response.text, str):
            raw_text = response.text
        elif hasattr(response, "text") and response.text is None:
            raw_text = ""
        else:
            logger.warning(
                "stt_openai_invalid_response model=%s response_type=%s",
                self._model,
                type(response).__name__,
            )
            raise STTFailedError("OpenAI STT returned an invalid response")

        text = raw_text.strip()
        if not text:
            return ""
        if is_prompt_echo(text):
            logger.warning("stt_openai_prompt_echo_filtered model=%s", self._model)
            raise SilentAudio("OpenAI STT echoed initial prompt")
        if is_stt_hallucination(text):
            logger.warning("stt_openai_hallucination_filtered model=%s", self._model)
            raise SilentAudio("OpenAI STT produced hallucinated output")
        return text

    async def transcribe_audio(self, audio: bytes) -> str:
        samples = decode_and_check_audio(audio)
        return await self.transcribe_samples(samples)


class WhisperSTTService:
    """faster-whisper medium CPU 지연 로딩 음성 인식 서비스 (origin/develop 기준선 동일 동작)."""

    def __init__(
        self,
        model_size: str | None = None,
        device: str | None = None,
        compute_type: str | None = None,
    ) -> None:
        settings = (
            get_settings()
            if (model_size is None or device is None or compute_type is None)
            else None
        )
        self._model_size = (
            model_size if model_size is not None else settings.whisper_model_size  # type: ignore[union-attr]
        )
        self._device = (
            device if device is not None else settings.whisper_device  # type: ignore[union-attr]
        )
        self._compute_type = (
            compute_type if compute_type is not None else settings.whisper_compute_type  # type: ignore[union-attr]
        )
        self._model: Any = None

    def _load_model(self) -> Any:
        if self._model is None:
            try:
                from faster_whisper import WhisperModel
            except ImportError as exc:
                raise RuntimeError(
                    "Install the combination-service runtime requirements for speech recognition."
                ) from exc
            self._model = WhisperModel(
                self._model_size,
                device=self._device,
                compute_type=self._compute_type,
            )
        return self._model

    def transcribe_audio(self, audio: bytes) -> str:
        samples = decode_recording(audio)
        model = self._load_model()
        with ai_call("stt", provider="whisper"):
            segments, _ = model.transcribe(samples, language="ko", vad_filter=True)
            # The model works while its segments are read.
            return " ".join(segment.text.strip() for segment in segments if segment.text.strip())

    def transcribe_file(self, audio_path: str | Path, language: str = "ko") -> str:
        model = self._load_model()
        segments, _ = model.transcribe(str(audio_path), language=language)
        return " ".join(segment.text.strip() for segment in segments if segment.text.strip())
