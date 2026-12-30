"""ORM models for EVT-006 inbox deduplication and product snapshots."""

from datetime import datetime
from decimal import Decimal

from sqlalchemy import (
    JSON,
    BigInteger,
    Boolean,
    CheckConstraint,
    DateTime,
    Index,
    Numeric,
    String,
    Text,
    func,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column

from app.core.database import Base

_JSON_VARIANT = JSON().with_variant(JSONB(), "postgresql")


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


class ProductSnapshot(Base):
    """Local product copy updated via EVT-006 (ProductChanged)."""

    __tablename__ = "product_snapshot"
    __table_args__ = (
        CheckConstraint("source_revision >= 0", name="ck_combination_product_snapshot_source_revision"),
    )

    product_id: Mapped[str] = mapped_column(String(64), primary_key=True)
    name: Mapped[str] = mapped_column(Text, nullable=False)
    brand: Mapped[str | None] = mapped_column(String(255), nullable=True)
    department: Mapped[str | None] = mapped_column(String(100), nullable=True)
    category_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    category_leaf: Mapped[str | None] = mapped_column(String(100), nullable=True)
    image_url: Mapped[str | None] = mapped_column(Text, nullable=True)
    product_url: Mapped[str | None] = mapped_column(Text, nullable=True)
    unit: Mapped[str | None] = mapped_column(Text, nullable=True)
    price_krw: Mapped[Decimal | None] = mapped_column(Numeric(14, 2), nullable=True)
    list_price_krw: Mapped[Decimal | None] = mapped_column(Numeric(14, 2), nullable=True)
    is_sold_out: Mapped[bool | None] = mapped_column(Boolean, nullable=True)
    recommendable: Mapped[bool | None] = mapped_column(Boolean, nullable=True)
    mode_scope: Mapped[str | None] = mapped_column(String(20), nullable=True)
    semantic_id: Mapped[str | None] = mapped_column(String(30), nullable=True)
    allergen_labels: Mapped[list[dict] | None] = mapped_column(_JSON_VARIANT, nullable=True)
    attribute_ids: Mapped[list[str] | None] = mapped_column(_JSON_VARIANT, nullable=True)
    source_review_count: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    source_average_rating: Mapped[Decimal | None] = mapped_column(Numeric(4, 2), nullable=True)
    load_batch_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    catalog_version: Mapped[str] = mapped_column(String(100), nullable=False)
    source_revision: Mapped[int] = mapped_column(BigInteger, nullable=False)
    source_payload: Mapped[dict | None] = mapped_column(_JSON_VARIANT, nullable=True)
    changed_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    deleted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    received_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.current_timestamp(),
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.current_timestamp(),
    )
