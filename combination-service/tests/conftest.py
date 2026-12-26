import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker
from sqlalchemy.pool import StaticPool

from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app
from app.models import combination as _combination_models  # noqa: F401
from app.models import shopping as _shopping_models  # noqa: F401
from app.services.combination_detail import parse_detail_inputs
from app.services.job_repository import JobRepository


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
    app.state.generation_repository = JobRepository(sessions)
    with TestClient(app, headers={"X-User-Id": "user-a"}) as client:
        yield client, sessions
    engine.dispose()


@pytest.fixture
def completed():
    root = Path(__file__).parent / "fixtures/combination"
    calculation = json.loads((root / "expected.json").read_text(encoding="utf-8"))
    display = json.loads((root / "detail_context.json").read_text(encoding="utf-8"))
    calculation["items"].append({
        "productId": "0003001", "quantity": 2, "unitPrice": 500, "amount": 1000,
    })
    calculation["itemCount"] += 1
    calculation["totalAmount"] += 1000
    display["context"]["items"].append({
        "itemId": "item-side", "productId": "0003001", "skuId": None,
        "role": "SIDE", "excluded": False,
    })
    display["products"].append({
        "productId": "0003001", "skuId": None, "name": "가상 사이드", "imageUrl": None,
        "price": 600, "discountPrice": 500, "saleStatus": "ON_SALE", "soldOut": False,
        "warnings": [], "allergyChecked": False,
    })
    context, products = parse_detail_inputs(display["context"], display["products"])
    return calculation, context, products


@pytest.fixture
def engine(tmp_path):
    engine = create_engine(f"sqlite:///{tmp_path / 'combination.sqlite'}")
    Base.metadata.create_all(engine)
    yield engine
    engine.dispose()
