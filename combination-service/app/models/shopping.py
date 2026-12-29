from sqlalchemy import JSON, Float, ForeignKey, String
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base


class Shopping(Base):
    __tablename__ = "ai_shopping_request"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    owner: Mapped[str] = mapped_column(String(128))
    payload: Mapped[dict] = mapped_column(JSON)
    revision: Mapped[int] = mapped_column(default=1)
    dirty_count: Mapped[bool] = mapped_column(default=False)
    expires: Mapped[float] = mapped_column(Float, index=True)


class Command(Base):
    __tablename__ = "ai_shopping_command"
    owner: Mapped[str] = mapped_column(String(128), primary_key=True)
    key: Mapped[str] = mapped_column(String(36), primary_key=True)
    request_id: Mapped[str] = mapped_column(
        ForeignKey("ai_shopping_request.id", ondelete="CASCADE"), index=True
    )
    body: Mapped[dict] = mapped_column(JSON)
    response: Mapped[dict] = mapped_column(JSON)


class CommandClaim(Base):
    __tablename__ = "ai_shopping_command_claim"
    owner: Mapped[str] = mapped_column(String(128), primary_key=True)
    key: Mapped[str] = mapped_column(String(36), primary_key=True)
    request_id: Mapped[str] = mapped_column(
        ForeignKey("ai_shopping_request.id", ondelete="CASCADE"), index=True
    )
    body: Mapped[dict] = mapped_column(JSON)
    fingerprint: Mapped[dict] = mapped_column(JSON)


class AiCallLog(Base):
    __tablename__ = "ai_call_log"
    request_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    model: Mapped[str] = mapped_column(String(255))
    input_tokens: Mapped[int | None]
    output_tokens: Mapped[int | None]
    latency_ms: Mapped[int]
    cost_usd: Mapped[float | None]
    status: Mapped[str] = mapped_column(String(16))
