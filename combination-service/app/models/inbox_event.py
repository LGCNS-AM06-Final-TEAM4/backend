"""SQLAlchemy ORM model for common-event compatible inbox deduplication."""

from datetime import datetime

from sqlalchemy import BigInteger, DateTime, Index, String, func
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base


class InboxEvent(Base):
    """Processed event receipt keyed by (consumer_name, event_id)."""

    __tablename__ = "inbox_event"
    __table_args__ = (
        Index(
            "ix_combination_inbox_event_aggregate",
            "consumer_name",
            "aggregate_id",
            "aggregate_revision",
        ),
    )

    consumer_name: Mapped[str] = mapped_column(String(100), primary_key=True)
    event_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    source_service: Mapped[str] = mapped_column(String(30), nullable=False)
    aggregate_id: Mapped[str] = mapped_column(String(64), nullable=False)
    aggregate_revision: Mapped[int] = mapped_column(BigInteger, nullable=False)
    processed_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.current_timestamp(),
    )
