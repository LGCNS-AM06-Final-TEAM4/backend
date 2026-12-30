"""Boundary for #129. All writes use the caller's transaction, never a second queue."""

from dataclasses import dataclass
from typing import Literal, Protocol
from uuid import UUID

from fastapi import Request
from pydantic import BaseModel, Field, HttpUrl, model_validator
from sqlalchemy.orm import Session

from app.api.common import Problem

TYPES = ("DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT")


class Card(BaseModel):
    eventCardId: str = Field(min_length=1)
    type: Literal["DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT"]
    title: str = Field(min_length=1)
    description: str
    imageUrl: HttpUrl | None
    imageStatus: Literal["PENDING", "READY", "FAILED"]
    # The occasion of the 기획전 card, on all cards of the run because it moves their dishes. Kept
    # for the combination and never sent to the screen.
    campaign: str | None = Field(default=None, exclude=True)
    # Product IDs of a ready-meal card. The combination buys what the card shows.
    meals: tuple[str, ...] = Field(default=(), exclude=True)

    def stored(self):
        private = {"campaign": self.campaign, "meals": list(self.meals)}
        return self.model_dump(mode="json") | {key: value for key, value in private.items() if value}

    @model_validator(mode="after")
    def check_image(self):
        if (self.imageStatus == "READY") != (self.imageUrl is not None):
            raise ValueError("Only ready images have a URL")
        return self


@dataclass(frozen=True)
class Snapshot:
    owner: str
    request_id: str
    revision: int
    conditions: dict
    utterance: str
    cook_mode: str


@dataclass(frozen=True)
class Job:
    job_id: UUID
    snapshot: Snapshot
    status: Literal["RUNNING", "SUCCEEDED", "FAILED", "CANCELED"]
    kind: Literal["EVENT_CARDS", "COMBINATION"] = "EVENT_CARDS"
    cards: tuple[Card, ...] = ()


class Jobs(Protocol):
    def start_cards(self, db: Session, snapshot: Snapshot, key: str) -> UUID:
        """Register RUNNING / EVENT_CARDS. Dispatch only after commit."""
        ...

    def transition(
        self,
        db: Session,
        job_id: UUID,
        owner: str,
        status: Literal["CANCELED", "SUCCEEDED", "FAILED"],
    ) -> bool:
        """Update only matching id + owner + RUNNING, return rowcount == 1. Never commit."""
        ...

    def read(self, db: Session, job_id: UUID) -> Job | None: ...


def jobs(request: Request) -> Jobs:
    backend = getattr(request.app.state, "shopping_jobs", None)
    if backend is None:
        raise Problem(503, "SERVICE_UNAVAILABLE")
    return backend


def card_job(db, backend: Jobs, row, *, field="_cardJob") -> Job | None:
    ref = row.payload.get(field)
    if not ref:
        return None
    job = backend.read(db, UUID(ref))
    if (
        not job
        or str(job.job_id) != ref
        or job.kind != "EVENT_CARDS"
        or (job.snapshot.owner, job.snapshot.request_id) != (row.owner, row.id)
    ):
        raise Problem(503, "SERVICE_UNAVAILABLE")
    return job


def current_cards(db, backend, row) -> tuple[Card, ...] | None:
    """None: no finished cards for the current conditions. (): finished, but no dish fits them."""
    job = card_job(db, backend, row)
    if job and job.status == "CANCELED" and job.snapshot.revision == row.revision:
        job = card_job(db, backend, row, field="_lastSuccessfulCardJob")
    if (
        row.payload["status"] != "CONFIRMED"
        or not job
        or job.status != "SUCCEEDED"
        or job.snapshot.revision != row.revision
    ):
        return None
    indexed = {card.type: card for card in job.cards}
    # There can be fewer than four cards when the conditions leave fewer dishes.
    if not len(job.cards) == len(indexed) == len({card.eventCardId for card in job.cards}):
        return None
    return tuple(indexed[k] for k in TYPES if k in indexed)
