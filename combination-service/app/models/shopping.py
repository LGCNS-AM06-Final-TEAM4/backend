from sqlalchemy import JSON, Float, String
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
