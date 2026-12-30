import re

import pytest
from sqlalchemy.orm import Session

from app.models.combination import Combination, CombinationOutbox
from app.schemas.combination_detail import CombinationUpdate
from app.services.combination_detail import DetailAssemblyError
from app.services.combination_editor import (
    CombinationError,
    edit_combination,
    owned_combination,
    render,
    store_completed_combination,
)


def test_slider_save_and_reload_with_main_fixed(engine, completed):
    calculation, context, products = completed
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", calculation, context, products)
        db.commit()
        outbox = db.query(CombinationOutbox).one()
        assert outbox.occurred_at.microsecond == 0
        assert re.fullmatch(
            r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z",
            outbox.payload["occurredAt"],
        )
        detail = render(row.calculation, context.model_validate(row.context), products)
        assert detail.sliderLevel == 1
        assert [level.totalAmount for level in detail.sliderLevels] == [7500, 8500]
        changed = edit_combination(db, row, CombinationUpdate(
            title="변경한 이름", sliderLevel=0,
        ), products, 1)
        assert changed.totalAmount == 7500
        assert changed.mainItems == detail.mainItems
        assert changed.excludedItems[0].productId == "0003001"
    with Session(engine) as db:
        row = owned_combination(db, context.combinationId, "user-1")
        detail = render(row.calculation, context.model_validate(row.context), products)
        assert detail == changed
        with pytest.raises(CombinationError, match="VERSION_CONFLICT"):
            edit_combination(db, row, CombinationUpdate(title="오래된 변경"), products, 1)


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
            edit_combination(db, row, CombinationUpdate(sliderLevel=99), completed[2], 1)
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
        assert db.query(CombinationOutbox).count() == 0


def test_concurrent_stale_snapshot_cannot_overwrite(engine, completed):
    with Session(engine) as seed:
        store_completed_combination(seed, "user-1", *completed)
        seed.commit()
    with Session(engine) as first, Session(engine) as second:
        row1 = owned_combination(first, completed[1].combinationId, "user-1")
        row2 = owned_combination(second, completed[1].combinationId, "user-1")
        edit_combination(first, row1, CombinationUpdate(title="먼저 저장"), completed[2], 1)
        with pytest.raises(CombinationError, match="VERSION_CONFLICT"):
            edit_combination(second, row2, CombinationUpdate(sliderLevel=0), completed[2], 1)
        assert not second.in_transaction()
    with Session(engine) as db:
        row = owned_combination(db, completed[1].combinationId, "user-1")
        assert row.context["title"] == "먼저 저장"
        assert row.context["sliderLevel"] == 1 and row.version == 2


def test_store_and_edit_persist_allergy_names_and_tolerate_legacy_reviews(engine, completed):
    calculation, context, products = completed
    products = [
        products[0].model_copy(
            update={"warnings": ["ALLERGY", "CANNOT_EAT"], "allergyNames": ["땅콩", "우유", "땅콩"]}
        ),
        products[1].model_copy(
            update={"warnings": ["CANNOT_EAT"], "allergyNames": ["땅콩"]}
        ),
        products[2],
    ]
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", calculation, context, products)
        db.commit()
        by_pid = {r["productId"]: r for r in row.product_reviews}
        assert by_pid["0001002"]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
        assert by_pid["0001002"]["allergyNames"] == ["땅콩", "우유"]
        # Stale allergyNames are stripped when ALLERGY warning is absent
        assert by_pid["0002001"]["warnings"] == ["CANNOT_EAT"]
        assert by_pid["0002001"]["allergyNames"] == []
        assert by_pid["0003001"]["allergyNames"] == []

        # Simulate legacy JSONB row without allergyNames key, then edit title via CMB-012 path
        row.product_reviews = [
            {k: v for k, v in review.items() if k != "allergyNames"}
            for review in row.product_reviews
        ]
        db.commit()

        changed = edit_combination(
            db, row, CombinationUpdate(title="레거시 호환 편집"), products, 1
        )
        assert changed.mainItems[0].allergyNames == ["땅콩", "우유"]
        assert changed.mainItems[1].allergyNames == []
        refreshed = owned_combination(db, context.combinationId, "user-1")
        refreshed_by_pid = {r["productId"]: r for r in refreshed.product_reviews}
        assert refreshed_by_pid["0001002"]["allergyNames"] == ["땅콩", "우유"]
        assert refreshed_by_pid["0002001"]["allergyNames"] == []
