"""SQLAlchemy ORM model for withdrawn-user tombstone and EVT-001 processing state."""

from datetime import datetime

from sqlalchemy import CheckConstraint, DateTime, String, func
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base


class WithdrawnUser(Base):
    """Durable withdrawal state per user (BLOCKED -> DONE / FAILED).

    Any row in this table blocks subsequent HTTP requests and background worker
    writes for ``user_id`` so deleted data cannot be recreated during or after
    EVT-001 cleanup.
    """

    __tablename__ = "withdrawn_user"
    __table_args__ = (
        CheckConstraint(
            "status IN ('BLOCKED', 'DONE', 'FAILED')",
            name="ck_combination_withdrawn_user_status",
        ),
    )

    user_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    request_id: Mapped[str] = mapped_column(String(64), nullable=False, unique=True)
    lifecycle_key: Mapped[str] = mapped_column(String(255), nullable=False)
    status: Mapped[str] = mapped_column(String(16), nullable=False, default="BLOCKED")
    error_code: Mapped[str | None] = mapped_column(String(100), nullable=True)
    withdrawn_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    completed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.current_timestamp(),
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.current_timestamp(),
    )
