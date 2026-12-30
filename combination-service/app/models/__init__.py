"""SQLAlchemy ORM models for the combination schema."""

from app.core.database import Base
from app.models.product_snapshot import InboxEvent, ProductSnapshot

__all__ = ["Base", "InboxEvent", "ProductSnapshot"]
