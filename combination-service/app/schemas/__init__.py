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


__all__ = ["CombinationHealthResponse", "HealthResponse"]
