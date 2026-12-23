"""Owned combination results; populated by the generation worker in its transaction."""

from sqlalchemy import JSON, Integer, String
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base


class Combination(Base):
    __tablename__ = "combination_detail"

    id: Mapped[str] = mapped_column(String(128), primary_key=True)
    owner: Mapped[str] = mapped_column(String(128), index=True)
    version: Mapped[int] = mapped_column(Integer, nullable=False)
    calculation: Mapped[dict] = mapped_column(JSON, nullable=False)
    context: Mapped[dict] = mapped_column(JSON, nullable=False)
    product_reviews: Mapped[list] = mapped_column(JSON, nullable=False)


class CombinationGenerationCommand(Base):
    """A transaction-scoped reservation also makes retries of generation idempotent."""

    __tablename__ = "combination_generation_command"

    id: Mapped[str] = mapped_column(String(128), primary_key=True)
    payload: Mapped[dict] = mapped_column(JSON, nullable=False)
