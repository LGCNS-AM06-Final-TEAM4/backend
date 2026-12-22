import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker
from sqlalchemy.pool import StaticPool

from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app


@pytest.fixture
def shopping():
    engine = create_engine(
        "sqlite://", connect_args={"check_same_thread": False}, poolclass=StaticPool
    )
    Base.metadata.create_all(engine)
    sessions = sessionmaker(engine)

    def db():
        with sessions() as session:
            yield session

    app = create_app(
        Settings(
            _env_file=None,
            db_password="test",
            trust_gateway=True,
            stt_enabled=True,
            llm_mode="mock",
        )
    )
    app.dependency_overrides[get_db] = db
    with TestClient(app, headers={"X-User-Id": "user-a"}) as client:
        yield client, sessions
    engine.dispose()
