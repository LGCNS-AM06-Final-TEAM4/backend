"""Durable generation jobs. DDL is managed by migrations/apply.psql, never create_all at startup."""

from sqlalchemy import JSON, CheckConstraint, Float, ForeignKey, Integer, String, UniqueConstraint
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base


class GenerationJob(Base):
    __tablename__ = "ai_generation_job"
    __table_args__ = (
        UniqueConstraint("owner_id", "kind", "command_key", name="uq_generation_command"),
        CheckConstraint("status IN ('RUNNING','SUCCEEDED','FAILED','CANCELED')"),
        CheckConstraint("kind IN ('COMBINATION','EVENT_CARDS')"),
        CheckConstraint(
            "kind <> 'COMBINATION' OR (status = 'SUCCEEDED' AND result_id IS NOT NULL) OR (status <> 'SUCCEEDED' AND result_id IS NULL)"
        ),
    )
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    owner_id: Mapped[str] = mapped_column(String(64))
    kind: Mapped[str] = mapped_column(String(24))
    command_key: Mapped[str] = mapped_column(String(36))
    body: Mapped[dict] = mapped_column(JSON)
    request_id: Mapped[str] = mapped_column(String(128))
    event_card_id: Mapped[str | None] = mapped_column(String(128))
    condition_revision: Mapped[int] = mapped_column(Integer)
    snapshot: Mapped[dict] = mapped_column(JSON)
    status: Mapped[str] = mapped_column(String(16), default="RUNNING")
    stage: Mapped[str] = mapped_column(String(24), default="UNDERSTANDING")
    result_id: Mapped[str | None] = mapped_column(String(36))
    error_code: Mapped[str | None] = mapped_column(String(64))
    diagnostics: Mapped[dict | None] = mapped_column(JSON)
    token: Mapped[str | None] = mapped_column(String(36))
    lease_until: Mapped[float | None] = mapped_column(Float)
    attempts: Mapped[int] = mapped_column(Integer, default=0)
    created_at: Mapped[float] = mapped_column(Float)


class CalculatedCombination(Base):
    __tablename__ = "calculated_combination"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    job_id: Mapped[str] = mapped_column(ForeignKey("ai_generation_job.id"), unique=True)
    owner_id: Mapped[str] = mapped_column(String(64))
    version: Mapped[int] = mapped_column(Integer, default=1)
    calculation: Mapped[dict] = mapped_column(JSON)
    created_at: Mapped[float] = mapped_column(Float)


class DraftOutbox(Base):
    __tablename__ = "combination_draft_outbox"
    event_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    job_id: Mapped[str] = mapped_column(ForeignKey("ai_generation_job.id"), unique=True)
    combination_id: Mapped[str] = mapped_column(
        ForeignKey("calculated_combination.id"), unique=True
    )
    payload: Mapped[dict] = mapped_column(JSON)
    created_at: Mapped[float] = mapped_column(Float)
    published_at: Mapped[float | None] = mapped_column(Float)
    attempts: Mapped[int] = mapped_column(Integer, default=0)
