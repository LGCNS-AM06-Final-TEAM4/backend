"""Pydantic schemas for combination-service."""

from pydantic import BaseModel


class HealthResponse(BaseModel):
    status: str
    service: str


class CombinationHealthResponse(HealthResponse):
    version: str
    model: str
    image_model: str
    whisper_model: str
    stt_backend: str
    stt_model: str
    stt_postprocess_enabled: bool


__all__ = ["CombinationHealthResponse", "HealthResponse"]
