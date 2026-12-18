from pathlib import Path
from typing import Any

from app.core.config import get_settings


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
            compute_type
            if compute_type is not None
            else settings.whisper_compute_type  # type: ignore[union-attr]
        )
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
