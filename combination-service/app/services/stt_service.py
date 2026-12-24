from io import BytesIO
from pathlib import Path
from typing import Any

import av
import numpy as np
from av.error import FFmpegError

from app.core.config import get_settings


class AudioTooLong(ValueError):
    pass


class InvalidAudio(ValueError):
    pass


def decode_recording(audio: bytes):
    """Decode at most one minute of mono PCM before allocating the model."""
    limit = 16000 * 60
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
            converter = av.AudioResampler(format="flt", layout="mono", rate=16000)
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


class WhisperSTTService:
    """faster-whisper medium CPU 지연 로딩 음성 인식 서비스 골격."""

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
        segments, _ = self._load_model().transcribe(samples, language="ko", vad_filter=True)
        return " ".join(segment.text.strip() for segment in segments if segment.text.strip())

    def transcribe_file(self, audio_path: str | Path, language: str = "ko") -> str:
        model = self._load_model()
        segments, _ = model.transcribe(str(audio_path), language=language)
        return " ".join(segment.text.strip() for segment in segments if segment.text.strip())
