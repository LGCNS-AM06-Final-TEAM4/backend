"""Synthetic completed combinations and an isolated persistent test database."""

import json
from pathlib import Path

import pytest
from sqlalchemy import create_engine

from app.core.database import Base

# Register the result mapping before Base.metadata.create_all.
from app.models.combination import Combination  # noqa: F401
from app.services.combination_detail import parse_detail_inputs


@pytest.fixture
def completed():
    root = Path(__file__).parent / "fixtures/combination"
    calculation = json.loads((root / "expected.json").read_text(encoding="utf-8"))
    display = json.loads((root / "detail_context.json").read_text(encoding="utf-8"))
    # A synthetic side candidate, not a recommendation about the original main recipe.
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
