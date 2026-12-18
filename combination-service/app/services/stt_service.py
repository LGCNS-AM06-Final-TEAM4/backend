from pathlib import Path
from typing import Any

from app.core.config import settings


class WhisperSTTService:
    """faster-whisper medium CPU 지연 로딩 음성 인식 서비스 골격."""

    def __init__(
        self,
        model_size: str | None = None,
        device: str | None = None,
        compute_type: str | None = None,
    ) -> None:
        self._model_size = model_size or settings.whisper_model_size
        self._device = device or settings.whisper_device
        self._compute_type = compute_type or settings.whisper_compute_type
        self._model: Any = None

    def _load_model(self) -> Any:
        if self._model is None:
            try:
                from faster_whisper import WhisperModel
            except ImportError as exc:
                raise RuntimeError(
                    "faster-whisper is not installed. Install optional extra: pip install -e '.[ai]'"
                ) from exc
            self._model = WhisperModel(
                self._model_size,
                device=self._device,
                compute_type=self._compute_type,
            )
        return self._model

    def transcribe_file(self, audio_path: str | Path, language: str = "ko") -> str:
        model = self._load_model()
        segments, _ = model.transcribe(str(audio_path), language=language)
        return " ".join(segment.text.strip() for segment in segments if segment.text.strip())
