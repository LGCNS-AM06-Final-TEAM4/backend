import json
from pathlib import Path

import pytest
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from app.core.database import Base
from app.models.combination import Combination
from app.schemas.combination_detail import CombinationUpdate
from app.services.combination_detail import DetailAssemblyError, parse_detail_inputs
from app.services.combination_editor import (
    CombinationError,
    edit_combination,
    owned_combination,
    render,
    store_completed_combination,
)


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


def test_slider_save_and_reload_with_main_fixed(engine, completed):
    calculation, context, products = completed
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", calculation, context, products)
        db.commit()
        detail = render(row.calculation, context.model_validate(row.context), products)
        assert detail.sliderLevel == 1
        assert [level.totalAmount for level in detail.sliderLevels] == [7500, 8500]
        changed = edit_combination(db, row, CombinationUpdate(
            version=1, title="변경한 이름", sliderLevel=0,
        ), products)
        assert changed.totalAmount == 7500
        assert changed.mainItems == detail.mainItems
        assert changed.excludedItems[0].productId == "0003001"
    with Session(engine) as db:
        row = owned_combination(db, context.combinationId, "user-1")
        detail = render(row.calculation, context.model_validate(row.context), products)
        assert detail == changed
        with pytest.raises(CombinationError, match="VERSION_CONFLICT"):
            edit_combination(db, row, CombinationUpdate(version=1, title="오래된 변경"), products)


def test_sold_out_and_price_changes_reprice_every_level(engine, completed):
    calculation, context, products = completed
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", calculation, context, products)
        products[0] = products[0].model_copy(update={"soldOut": True, "saleStatus": "SOLD_OUT"})
        products[2] = products[2].model_copy(update={"discountPrice": 700})
        detail = render(row.calculation, context.model_validate(row.context), products)
        assert detail.totalAmount == 5900
        assert detail.soldOutCount == 1
        assert [level.totalAmount for level in detail.sliderLevels] == [4500, 5900]


def test_other_owner_and_missing_are_blocked(engine, completed):
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()
        with pytest.raises(CombinationError) as denied:
            owned_combination(db, completed[1].combinationId, "user-2")
        assert denied.value.status == 403
        with pytest.raises(CombinationError) as missing:
            owned_combination(db, "missing", "user-1")
        assert missing.value.status == 404


def test_invalid_level_does_not_save(engine, completed):
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        db.commit()
        with pytest.raises(CombinationError, match="INVALID_SLIDER_LEVEL"):
            edit_combination(db, row, CombinationUpdate(version=1, sliderLevel=99), completed[2])
        db.expire_all()
        assert db.get(Combination, row.id).version == 1


def test_incomplete_result_is_not_persisted(engine, completed):
    calculation, context, products = completed
    calculation["status"] = "FAILED"
    with Session(engine) as db, pytest.raises(DetailAssemblyError, match="NOT_COMPLETE"):
        store_completed_combination(db, "user-1", calculation, context, products)


def test_worker_transaction_can_rollback(engine, completed):
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.rollback()
    with Session(engine) as db:
        assert db.get(Combination, completed[1].combinationId) is None
