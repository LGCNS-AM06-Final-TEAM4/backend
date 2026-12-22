from sqlalchemy import JSON, String, Float, ForeignKey
from sqlalchemy.orm import mapped_column, Mapped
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
