from datetime import UTC, datetime, timedelta
from uuid import uuid4

import httpx
import pytest
from sqlalchemy import event
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from app.api.combination_details import current_products
from app.core.config import Settings
from app.core.database import get_db
from app.main import create_app
from app.models.combination import (
    Combination,
    CombinationOutbox,
    CombinationSaveCommand,
)
from app.schemas.combination_detail import CombinationUpdate, DetailContext
from app.services.card_images import CardImage
from app.services.combination_detail import DetailAssemblyError
from app.services.combination_editor import (
    CombinationError,
    combination_snapshot,
    edit_combination,
    format_utc_seconds,
    owned_combination_snapshot,
    save_combination,
    save_edit,
    select_level,
    store_completed_combination,
)


@pytest.fixture
def save_api(engine, completed):
    app = create_app(Settings(
        _env_file=None,
        db_password="test-only",
        trust_gateway=True,
        internal_key="internal-test",
    ))

    def database():
        with Session(engine) as db:
            yield db

    app.dependency_overrides[get_db] = database
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()
    path = f"/api/v1/combinations/{completed[1].combinationId}"
    snapshot_path = f"/internal/v1/combinations/{completed[1].combinationId}/snapshot"
    return app, path, snapshot_path


@pytest.mark.asyncio
async def test_save_success_replay_and_payload_mismatch(save_api):
    app, path, _ = save_api
    key = str(uuid4())
    headers = {"X-User-Id": "user-1", "Idempotency-Key": key, "If-Match": "1"}
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        first = await client.put(path + "/saved", headers=headers, json={"saved": True})
        replay = await client.put(path + "/saved", headers=headers, json={"saved": True})
        mismatch = await client.put(path + "/saved", headers={
            **headers,
            "If-Match": "2",
        }, json={"saved": True})

    assert first.status_code == 200
    data = first.json()["data"]
    assert data["combinationId"].endswith("combination-sample-001")
    assert data["saved"] is True
    assert data["version"] == 1
    assert replay.status_code == 200
    assert replay.json() == first.json()
    assert mismatch.status_code == 422
    assert mismatch.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"


@pytest.mark.asyncio
async def test_save_validation_owner_version_and_no_save_event(save_api, engine):
    app, path, _ = save_api
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        missing_key = await client.put(
            path + "/saved",
            headers={"X-User-Id": "user-1", "If-Match": "1"},
            json={"saved": True},
        )
        missing_match = await client.put(
            path + "/saved",
            headers={"X-User-Id": "user-1", "Idempotency-Key": str(uuid4())},
            json={"saved": True},
        )
        disabled = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": False},
        )
        stale = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "2",
            },
            json={"saved": True},
        )
        forbidden = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-2",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )

    assert missing_key.status_code == 400
    assert missing_match.status_code == 428
    assert disabled.status_code == 400
    assert stale.status_code == 409
    assert forbidden.status_code == 403
    with Session(engine) as db:
        row = db.get(Combination, "combination-sample-001")
        assert row.version == 1
        assert row.context["saved"] is False
        assert db.query(CombinationOutbox).count() == 1
        assert db.query(CombinationOutbox).one().payload["action"] == "DRAFT"


@pytest.mark.asyncio
async def test_save_concurrent_duplicates_and_transaction_rollbacks(save_api, engine):
    app, path, _ = save_api
    key = str(uuid4())
    headers = {"X-User-Id": "user-1", "Idempotency-Key": key, "If-Match": "1"}
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        responses = await __import__("asyncio").gather(*[
            client.put(path + "/saved", headers=headers, json={"saved": True})
            for _ in range(4)
        ])

    assert [response.status_code for response in responses] == [200, 200, 200, 200]
    assert len({response.json()["data"]["eventId"] for response in responses}) == 1
    with Session(engine) as db:
        rows = db.query(CombinationOutbox).all()
        assert len(rows) == 2
        assert sum(row.payload["action"] == "SAVE" for row in rows) == 1
        save_row = next(row for row in rows if row.payload["action"] == "SAVE")
        assert save_row.event_type == "CombinationSaveRequested"
        assert save_row.aggregate_type == "Combination"
        assert save_row.aggregate_id == "combination-sample-001"
        assert save_row.aggregate_revision == 1
        assert save_row.schema_version == "1"
        assert save_row.payload["eventId"] == save_row.event_id
        assert save_row.payload["action"] == "SAVE"
        assert save_row.payload["combinationId"] == "combination-sample-001"


@pytest.mark.asyncio
async def test_snapshot_auth_owner_and_current_included_items(save_api, engine):
    app, _, snapshot_path = save_api
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        missing = await client.get(snapshot_path)
        unauthorized = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "wrong"},
        )
        forbidden = await client.get(
            snapshot_path,
            params={"userId": "user-2"},
            headers={"X-Internal-Key": "internal-test"},
        )

    assert missing.status_code == 401
    assert unauthorized.status_code == 401
    assert forbidden.status_code == 403

    with Session(engine) as db:
        row = db.get(Combination, "combination-sample-001")
        context = dict(row.context)
        context["items"] = [
            {**context["items"][0], "excluded": True},
            context["items"][1],
        ]
        row.context = context
        row.product_reviews = [
            {**review, "warnings": ["ALLERGY"]}
            if review["productId"] == "0001002"
            else {**review, "warnings": ["CANNOT_EAT"]}
            for review in row.product_reviews
        ]
        db.commit()

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        result = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )

    assert result.status_code == 200
    data = result.json()["data"]
    assert data["items"] == [{
        "productId": "0002001",
        "skuId": None,
        "quantity": 1,
        "role": "MAIN",
    }]
    assert data["allergyWarningCount"] == 0
    assert data["cannotEatWarningCount"] == 1
    assert data["situationKey"] == "GENERAL"
    assert data["mode"] == "COOK"
    assert data["servings"] == 1

    with Session(engine) as db:
        row = db.get(Combination, "combination-sample-001")
        context = dict(row.context)
        context["items"] = [
            {**context["items"][0], "excluded": False},
            context["items"][1],
        ]
        row.context = context
        db.commit()

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        restored = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )

    assert restored.status_code == 200
    assert len(restored.json()["data"]["items"]) == 2
    assert restored.json()["data"]["allergyWarningCount"] == 1
    assert restored.json()["data"]["cannotEatWarningCount"] == 1


def test_save_outbox_insert_and_context_roll_back(engine, completed):
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    def fail_save_outbox_insert(
        conn, cursor, statement, parameters, context, executemany
    ):
        del conn, cursor, context, executemany
        if "INSERT INTO outbox_event" in statement:
            raise IntegrityError(
                statement,
                parameters,
                RuntimeError("SAVE_OUTBOX_INSERT_FAILED"),
            )

    event.listen(engine, "before_cursor_execute", fail_save_outbox_insert)
    try:
        with Session(engine) as db:
            with pytest.raises(IntegrityError, match="SAVE_OUTBOX_INSERT_FAILED"):
                save_combination(
                    db,
                    completed[1].combinationId,
                    "user-1",
                    str(uuid4()),
                    1,
                    True,
                )
            db.rollback()
    finally:
        event.remove(engine, "before_cursor_execute", fail_save_outbox_insert)

    with Session(engine) as db:
        row = db.get(Combination, completed[1].combinationId)
        assert row.version == 1
        assert row.context["saved"] is False
        assert row.last_save_occurred_at is None
        assert db.query(CombinationSaveCommand).count() == 0
        assert db.query(CombinationOutbox).count() == 1
        draft = db.query(CombinationOutbox).one()
        assert draft.payload["action"] == "DRAFT"


@pytest.mark.asyncio
async def test_false_saved_is_never_an_event(save_api, engine):
    app, path, _ = save_api
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        key = str(uuid4())
        first = await client.put(
            path + "/saved",
            headers={"X-User-Id": "user-1", "Idempotency-Key": key, "If-Match": "1"},
            json={"saved": False},
        )
        assert first.status_code == 400
        assert first.json()["error"]["code"] == "VALIDATION_ERROR"
        saved = await client.put(
            path + "/saved",
            headers={"X-User-Id": "user-1", "Idempotency-Key": key, "If-Match": "1"},
            json={"saved": True},
        )
        assert saved.status_code == 200
        saved_event_id = saved.json()["data"]["eventId"]
        false_again = await client.put(
            path + "/saved",
            headers={"X-User-Id": "user-1", "Idempotency-Key": key, "If-Match": "1"},
            json={"saved": False},
        )
        assert false_again.status_code == 422
        assert false_again.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"

    with Session(engine) as db:
        outbox_rows = db.query(CombinationOutbox).all()
        draft_rows = [row for row in outbox_rows if row.payload["action"] == "DRAFT"]
        save_rows = [row for row in outbox_rows if row.payload["action"] == "SAVE"]
        assert len(draft_rows) == 1
        assert len(save_rows) == 1
        assert save_rows[0].event_id == saved_event_id
        commands = db.query(CombinationSaveCommand).all()
        assert len(commands) == 1
        assert commands[0].event_id == saved_event_id
        assert commands[0].response["eventId"] == saved_event_id


@pytest.mark.parametrize("missing_quantity", [True, False])
def test_save_rejects_invalid_quantity_or_product_id(engine, completed, missing_quantity):
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        db.commit()
        calculation = dict(row.calculation)
        items = list(calculation["items"])
        if missing_quantity:
            items[0] = {key: value for key, value in items[0].items() if key != "quantity"}
        else:
            items[0] = {**items[0], "productId": "x" * 65}
        calculation["items"] = items
        row.calculation = calculation
        db.commit()
        with pytest.raises(CombinationError, match="VALIDATION_ERROR"):
            save_combination(
                db,
                completed[1].combinationId,
                "user-1",
                str(uuid4()),
                1,
                True,
            )
        db.rollback()
    with Session(engine) as db:
        assert db.query(CombinationOutbox).count() == 1
        assert db.query(CombinationSaveCommand).count() == 0


def test_save_rejects_oversized_sku(engine, completed):
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        db.commit()
        context = DetailContext.model_validate(row.context)
        oversized = context.items[0].model_copy(update={"skuId": "s" * 65})
        row.context = context.model_copy(
            update={"items": [oversized, *context.items[1:]]}
        ).model_dump(mode="json")
        db.commit()
        with pytest.raises(CombinationError, match="VALIDATION_ERROR"):
            save_combination(
                db,
                completed[1].combinationId,
                "user-1",
                str(uuid4()),
                1,
                True,
            )
        db.rollback()


def test_save_then_patch_and_item_edit_preserve_saved(engine, completed):
    with Session(engine) as seed:
        store_completed_combination(seed, "user-1", *completed)
        seed.commit()

    with Session(engine) as db:
        key = str(uuid4())
        saved = save_combination(
            db,
            completed[1].combinationId,
            "user-1",
            key,
            1,
            True,
        )
        assert saved["eventId"]
        saved_row = db.get(Combination, completed[1].combinationId)
        initial_save_at = format_utc_seconds(saved_row.last_save_occurred_at)
        assert initial_save_at is not None

    with Session(engine) as db:
        row = db.get(Combination, completed[1].combinationId)
        changed = edit_combination(
            db,
            row,
            CombinationUpdate(title="SAVE 후 편집"),
            completed[2],
            1,
        )
        assert changed.version == 2
        db.commit()

    with Session(engine) as db:
        row = db.get(Combination, completed[1].combinationId)
        assert row.context["saved"] is True
        assert row.context["title"] == "SAVE 후 편집"
        assert format_utc_seconds(row.last_save_occurred_at) == initial_save_at

        replay = save_combination(
            db,
            completed[1].combinationId,
            "user-1",
            key,
            1,
            True,
        )
        assert replay["eventId"] == saved["eventId"]

        context = DetailContext.model_validate(row.context)
        save_edit(db, row, context, completed[2], row.calculation)

    with Session(engine) as db:
        from app.services.item_edit import change_items, commit_items

        row = db.get(Combination, completed[1].combinationId)
        assert row.context["saved"] is True
        assert row.version == 3
        assert format_utc_seconds(row.last_save_occurred_at) == initial_save_at

        # CMB-014/016/017 item edit path (commit_items) also preserves saved & last_save_occurred_at
        detached = owned_combination_snapshot(db, completed[1].combinationId, "user-1")
        ctx = DetailContext.model_validate(detached.context)
        side_item = next(item for item in ctx.items if item.role == "SIDE")
        excluded_target = side_item.model_copy(update={"excluded": True})
        prepared = (
            change_items(ctx, excluded_target),
            completed[2],
            detached.calculation,
            excluded_target.itemId,
        )
        item_result = commit_items(db, detached, prepared)
        assert item_result["version"] == 4

    with Session(engine) as db:
        row = db.get(Combination, completed[1].combinationId)
        assert row.version == 4
        assert row.context["saved"] is True
        assert format_utc_seconds(row.last_save_occurred_at) == initial_save_at


def test_edit_then_save_uses_lock_version(engine, completed):
    with Session(engine) as seed:
        store_completed_combination(seed, "user-1", *completed)
        seed.commit()

    with Session(engine) as db:
        row = db.get(Combination, completed[1].combinationId)
        edit_combination(db, row, CombinationUpdate(title="먼저 편집"), completed[2], 1)

    with Session(engine) as db:
        with pytest.raises(CombinationError, match="VERSION_CONFLICT"):
            save_combination(
                db,
                completed[1].combinationId,
                "user-1",
                str(uuid4()),
                1,
                True,
            )
        db.rollback()
    with Session(engine) as db:
        assert db.query(CombinationSaveCommand).count() == 0
        assert sum(row.payload["action"] == "SAVE" for row in db.query(CombinationOutbox).all()) == 0


@pytest.mark.parametrize("edit_kind", ["patch", "item_edit", "same_session_stale_cache"])
def test_stale_edit_after_save_commit_preserves_saved(engine, completed, edit_kind):
    cid = completed[1].combinationId
    with Session(engine) as seed:
        store_completed_combination(seed, "user-1", *completed)
        seed.commit()

    if edit_kind == "same_session_stale_cache":
        with Session(engine, expire_on_commit=False) as edit_db:
            stale_row = edit_db.get(Combination, cid)
            assert stale_row.context["saved"] is False
            stale_context = select_level(DetailContext.model_validate(stale_row.context), 0)
            assert stale_context.saved is False
            edit_db.commit()  # end SQLite read txn while keeping stale row in identity map

            with Session(engine) as save_db:
                save_combination(save_db, cid, "user-1", str(uuid4()), 1, True)

            result = save_edit(
                edit_db, stale_row, stale_context, completed[2], stale_row.calculation
            )
            assert result.version == 2
            assert result.saved is True
    else:
        with Session(engine) as edit_db:
            stale_row = owned_combination_snapshot(edit_db, cid, "user-1")
            assert stale_row.context["saved"] is False
            stale_context = select_level(DetailContext.model_validate(stale_row.context), 0)

            with Session(engine) as save_db:
                save_combination(save_db, cid, "user-1", str(uuid4()), 1, True)

            if edit_kind == "patch":
                result = edit_combination(
                    edit_db,
                    stale_row,
                    CombinationUpdate(title="SAVE 직후 PATCH"),
                    completed[2],
                    1,
                )
            else:
                result = save_edit(
                    edit_db, stale_row, stale_context, completed[2], stale_row.calculation
                )
            assert result.version == 2
            assert result.saved is True

    with Session(engine) as verify_db:
        row = verify_db.get(Combination, cid)
        save_outbox = next(
            outbox
            for outbox in verify_db.query(CombinationOutbox).all()
            if outbox.payload["action"] == "SAVE"
        )
        assert row.version == 2
        assert row.context["saved"] is True
        assert format_utc_seconds(row.last_save_occurred_at) == save_outbox.payload["occurredAt"]
        if edit_kind == "patch":
            assert row.context["title"] == "SAVE 직후 PATCH"
        else:
            side = next(item for item in row.context["items"] if item["itemId"] == "item-side")
            assert side["excluded"] is True


@pytest.mark.asyncio
async def test_save_outbox_and_snapshot_match_with_side_quantity_sku_and_dual_warnings(
    save_api, engine
):
    app, path, snapshot_path = save_api
    cid = "combination-sample-001"

    with Session(engine) as db:
        row = db.get(Combination, cid)
        context = dict(row.context)
        context["items"] = [
            {
                "itemId": "item-rice",
                "productId": "0001002",
                "skuId": "sku-main-001",
                "role": "MAIN",
                "excluded": False,
            },
            {
                "itemId": "item-chicken",
                "productId": "0002001",
                "skuId": None,
                "role": "MAIN",
                "excluded": False,
            },
            {
                "itemId": "item-side",
                "productId": "0003001",
                "skuId": "sku-side-003",
                "role": "SIDE",
                "excluded": False,
            },
            {
                "itemId": "item-side-excluded",
                "productId": "0004001",
                "skuId": "sku-excluded-004",
                "role": "SIDE",
                "excluded": True,
            },
        ]
        row.context = context
        calculation = dict(row.calculation)
        calculation["items"] = [
            *calculation["items"],
            {"productId": "0004001", "quantity": 1, "unitPrice": 700, "amount": 700},
        ]
        row.calculation = calculation
        row.product_reviews = [
            {**review, "warnings": ["ALLERGY", "CANNOT_EAT"]}
            if review["productId"] == "0001002"
            else {**review, "warnings": ["CANNOT_EAT"]}
            if review["productId"] == "0002001"
            else {**review, "warnings": ["ALLERGY"]}
            for review in row.product_reviews
        ] + [
            {
                "productId": "0004001",
                "skuId": "sku-excluded-004",
                "warnings": ["ALLERGY", "CANNOT_EAT"],
                "allergyChecked": True,
                "name": "제외 사이드",
                "imageUrl": None,
                "price": 700,
                "discountPrice": 700,
                "saleStatus": "ON_SALE",
                "soldOut": False,
            }
        ]
        db.commit()

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        saved = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )
        snapshot = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )

    assert saved.status_code == 200
    assert snapshot.status_code == 200
    snapshot_data = snapshot.json()["data"]

    with Session(engine) as db:
        save_outbox = next(
            row
            for row in db.query(CombinationOutbox).all()
            if row.payload["action"] == "SAVE"
        )
        outbox_payload = save_outbox.payload

    expected_items = [
        {"productId": "0001002", "skuId": "sku-main-001", "quantity": 3, "role": "MAIN"},
        {"productId": "0002001", "skuId": None, "quantity": 1, "role": "MAIN"},
        {"productId": "0003001", "skuId": "sku-side-003", "quantity": 2, "role": "SIDE"},
    ]
    assert snapshot_data["items"] == expected_items
    assert outbox_payload["items"] == snapshot_data["items"]
    for field in (
        "combinationId",
        "title",
        "imageUrl",
        "version",
        "situationKey",
        "mode",
        "servings",
    ):
        assert snapshot_data[field] == outbox_payload[field]
    assert snapshot_data["allergyWarningCount"] == 2
    assert snapshot_data["cannotEatWarningCount"] == 2


@pytest.mark.parametrize("case", ["non_dict", "long_product_id", "all_excluded"])
def test_snapshot_rejects_malformed_items_and_empty_snapshot(engine, completed, case):
    cid = completed[1].combinationId
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        db.commit()
        if case == "non_dict":
            row.calculation = {**row.calculation, "items": ["not-a-dict"]}
        elif case == "long_product_id":
            items = list(row.calculation["items"])
            items[0] = {**items[0], "productId": "p" * 65}
            row.calculation = {**row.calculation, "items": items}
        else:
            context = dict(row.context)
            context["items"] = [{**item, "excluded": True} for item in context["items"]]
            row.context = context
        db.commit()

        with pytest.raises(CombinationError, match="VALIDATION_ERROR") as exc_info:
            combination_snapshot(db, cid, "user-1")
        assert exc_info.value.status == 400


def test_snapshot_handles_null_warnings_safely(engine, completed):
    cid = completed[1].combinationId
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        row.product_reviews = [
            {**review, "warnings": None} for review in row.product_reviews
        ]
        db.commit()

        result = combination_snapshot(db, cid, "user-1")
        assert len(result.items) == 3
        assert result.allergyWarningCount == 0
        assert result.cannotEatWarningCount == 0


@pytest.mark.asyncio
async def test_save_and_snapshot_boundary_404_401_and_cross_combination_key_422(
    save_api, engine, completed
):
    app, path, _ = save_api
    other_id = "combination-sample-002"
    other_context = completed[1].model_copy(update={"combinationId": other_id})
    with Session(engine) as db:
        store_completed_combination(db, "user-1", completed[0], other_context, completed[2])
        db.commit()

    shared_key = str(uuid4())
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        unauth_save = await client.put(
            path + "/saved",
            headers={"Idempotency-Key": str(uuid4()), "If-Match": "1"},
            json={"saved": True},
        )
        not_found_save = await client.put(
            "/api/v1/combinations/missing-combination/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )
        not_found_snapshot = await client.get(
            "/internal/v1/combinations/missing-combination/snapshot",
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )
        first_save = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": shared_key,
                "If-Match": "1",
            },
            json={"saved": True},
        )
        cross_combination_save = await client.put(
            f"/api/v1/combinations/{other_id}/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": shared_key,
                "If-Match": "1",
            },
            json={"saved": True},
        )

    assert unauth_save.status_code == 401
    assert not_found_save.status_code == 404
    assert not_found_save.json()["error"]["code"] == "COMBINATION_NOT_FOUND"
    assert not_found_snapshot.status_code == 404
    assert not_found_snapshot.json()["error"]["code"] == "COMBINATION_NOT_FOUND"
    assert first_save.status_code == 200
    assert cross_combination_save.status_code == 422
    assert cross_combination_save.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"

    with Session(engine) as db:
        other_row = db.get(Combination, other_id)
        assert other_row.context["saved"] is False
        other_saves = [
            row
            for row in db.query(CombinationOutbox).all()
            if row.aggregate_id == other_id and row.payload["action"] == "SAVE"
        ]
        assert other_saves == []


def test_save_edit_rolls_back_on_render_detail_assembly_error(engine, completed, monkeypatch):
    cid = completed[1].combinationId
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    def fail_render(*args, **kwargs):
        raise DetailAssemblyError("SLIDER_SNAPSHOT_INVALID")

    monkeypatch.setattr("app.services.combination_editor.render", fail_render)
    with Session(engine) as db:
        row = owned_combination_snapshot(db, cid, "user-1")
        context = DetailContext.model_validate(row.context)
        with pytest.raises(DetailAssemblyError, match="SLIDER_SNAPSHOT_INVALID"):
            save_edit(db, row, context, completed[2], row.calculation)
        assert not db.in_transaction()

    with Session(engine) as db:
        row = db.get(Combination, cid)
        assert row.version == 1


@pytest.mark.asyncio
async def test_detail_reflects_order_delete_and_pending_window_after_cmb018_save(
    engine, completed, monkeypatch,
):
    from app.api.combination_details import current_products

    base_time = datetime(2026, 12, 28, 5, 0, 0, tzinfo=UTC)
    clock = {"now": base_time}
    monkeypatch.setattr("app.services.combination_editor.utc_now_seconds", lambda: clock["now"])
    monkeypatch.setattr("app.api.combination_details._utc_now", lambda: clock["now"])

    app = create_app(Settings(
        _env_file=None,
        db_password="test-only",
        trust_gateway=True,
        internal_key="internal-test",
        order_service_url="http://order-service:8086",
        order_save_pending_seconds=30,
    ))

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        async def current(self, context, owner, reviews):
            return completed[2]

    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = lambda: Products()
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    order_state = {"mode": "DRAFT", "calls": 0, "saved_state_at": None}
    real_async_client = httpx.AsyncClient

    def order_handler(request: httpx.Request) -> httpx.Response:
        order_state["calls"] += 1
        assert request.headers.get("X-Internal-Key") == "internal-test"
        if order_state["mode"] == "SAVED":
            return httpx.Response(200, json={
                "success": True,
                "data": {
                    "savedCombinationId": "sc-1",
                    "saved": True,
                    "status": "SAVED",
                    "version": 1,
                    "savedStateAt": order_state["saved_state_at"],
                },
                "error": None,
            })
        if order_state["mode"] == "DRAFT":
            return httpx.Response(200, json={
                "success": True,
                "data": {
                    "savedCombinationId": "sc-1",
                    "saved": False,
                    "status": "DRAFT",
                    "version": 1,
                    "savedStateAt": None,
                },
                "error": None,
            })
        if order_state["mode"] == "DELETED":
            return httpx.Response(200, json={
                "success": True,
                "data": {
                    "savedCombinationId": "sc-1",
                    "saved": False,
                    "status": "DELETED",
                    "version": 1,
                    "savedStateAt": order_state["saved_state_at"],
                },
                "error": None,
            })
        return httpx.Response(404, json={
            "success": False,
            "data": None,
            "error": {
                "code": "MY_COMBINATION_NOT_FOUND",
                "message": "내 조합을 찾을 수 없어요.",
            },
        })

    monkeypatch.setattr(
        "app.api.combination_details.httpx.AsyncClient",
        lambda **kwargs: real_async_client(
            transport=httpx.MockTransport(order_handler), **kwargs,
        ),
    )

    path = f"/api/v1/combinations/{completed[1].combinationId}"
    async with real_async_client(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        saved = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )
        assert saved.status_code == 200
        assert saved.json()["data"]["saved"] is True

        # Right after CMB-018: Order still shows DRAFT (savedStateAt=None) -> pending keeps True
        clock["now"] = base_time + timedelta(seconds=5)
        pending_draft = await client.get(path, headers={"X-User-Id": "user-1"})
        assert pending_draft.status_code == 200
        assert pending_draft.json()["data"]["saved"] is True
        assert "lastSaveOccurredAt" not in pending_draft.json()["data"]

        # Right after CMB-018: DRAFT not arrived yet (404 MY_COMBINATION_NOT_FOUND) -> True (1 call)
        order_state["mode"] = "NOT_FOUND"
        pending_404 = await client.get(path, headers={"X-User-Id": "user-1"})
        assert pending_404.status_code == 200
        assert pending_404.json()["data"]["saved"] is True
        assert order_state["calls"] == 2

        # Order consumes SAVE -> 200 SAVED -> True
        order_state["mode"] = "SAVED"
        order_state["saved_state_at"] = "2026-12-28T05:00:00Z"
        after_consume = await client.get(path, headers={"X-User-Id": "user-1"})
        assert after_consume.status_code == 200
        assert after_consume.json()["data"]["saved"] is True

        # Order deletes combination (PR #292 200 DELETED with savedStateAt >= lastSaveOccurredAt)
        order_state["mode"] = "DELETED"
        order_state["saved_state_at"] = "2026-12-28T05:00:05Z"
        after_delete = await client.get(path, headers={"X-User-Id": "user-1"})
        assert after_delete.status_code == 200
        assert after_delete.json()["data"]["saved"] is False

        # Re-save at 05:00:10Z while Order still has older DELETED(05:00:05Z) -> pending keeps True
        clock["now"] = base_time + timedelta(seconds=10)
        resaved = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )
        assert resaved.status_code == 200
        resave_pending = await client.get(path, headers={"X-User-Id": "user-1"})
        assert resave_pending.status_code == 200
        assert resave_pending.json()["data"]["saved"] is True

        # Pending window expires (>30s after 05:00:10Z) -> Order wins (False) even on 404/DELETED
        clock["now"] = base_time + timedelta(seconds=45)
        expired_deleted = await client.get(path, headers={"X-User-Id": "user-1"})
        assert expired_deleted.status_code == 200
        assert expired_deleted.json()["data"]["saved"] is False

        order_state["mode"] = "NOT_FOUND"
        expired_404 = await client.get(path, headers={"X-User-Id": "user-1"})
        assert expired_404.status_code == 200
        assert expired_404.json()["data"]["saved"] is False


@pytest.mark.asyncio
async def test_save_records_matching_occurred_at_blocks_future_reuse_and_replay_preserves_it(
    engine, completed, monkeypatch,
):
    cid = completed[1].combinationId
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    t0 = datetime(2026, 12, 28, 5, 0, 10, tzinfo=UTC)
    clock = {"now": t0}
    monkeypatch.setattr("app.services.combination_editor.utc_now_seconds", lambda: clock["now"])

    first_key = str(uuid4())
    with Session(engine) as db:
        first = save_combination(db, cid, "user-1", first_key, 1, True)

    with Session(engine) as db:
        row = db.get(Combination, cid)
        save_outbox = db.get(CombinationOutbox, first["eventId"])
        assert "lastSaveOccurredAt" not in row.context
        assert DetailContext.model_validate(row.context).saved is True
        assert format_utc_seconds(row.last_save_occurred_at) == "2026-12-28T05:00:10Z"
        assert save_outbox.payload["occurredAt"] == "2026-12-28T05:00:10Z"
        assert format_utc_seconds(save_outbox.occurred_at) == "2026-12-28T05:00:10Z"

    # Replay with same Idempotency-Key after clock advances must NOT overwrite timestamp or outbox.
    clock["now"] = t0 + timedelta(seconds=20)
    with Session(engine) as db:
        replay = save_combination(db, cid, "user-1", first_key, 1, True)
        assert replay == first

    with Session(engine) as db:
        row = db.get(Combination, cid)
        save_rows = [
            item for item in db.query(CombinationOutbox).all() if item.payload["action"] == "SAVE"
        ]
        assert len(save_rows) == 1
        assert format_utc_seconds(row.last_save_occurred_at) == "2026-12-28T05:00:10Z"

    # Small backward clock skew (1s and 5s) preserves previous_save_at so Order does not drop SAVE.
    for skew_seconds in (1, 5):
        clock["now"] = t0 - timedelta(seconds=skew_seconds)
        with Session(engine) as db:
            skewed = save_combination(db, cid, "user-1", str(uuid4()), 1, True)
            assert skewed["eventId"] != first["eventId"]

        with Session(engine) as db:
            row = db.get(Combination, cid)
            skewed_outbox = db.get(CombinationOutbox, skewed["eventId"])
            assert format_utc_seconds(row.last_save_occurred_at) == "2026-12-28T05:00:10Z"
            assert skewed_outbox.payload["occurredAt"] == "2026-12-28T05:00:10Z"
            assert format_utc_seconds(skewed_outbox.occurred_at) == "2026-12-28T05:00:10Z"

    # Future DB timestamp beyond 5s skew cap (6s and 1h): must NOT reuse future value; use now_sec.
    for idx, future_delta in enumerate((timedelta(seconds=6), timedelta(hours=1)), start=1):
        now_sec = t0 + timedelta(seconds=30 * idx)
        expected_iso = format_utc_seconds(now_sec)
        clock["now"] = now_sec
        with Session(engine) as db:
            row = db.get(Combination, cid)
            row.last_save_occurred_at = now_sec + future_delta
            db.commit()

        with Session(engine) as db:
            clamped = save_combination(db, cid, "user-1", str(uuid4()), 1, True)
            assert clamped["eventId"] != first["eventId"]

        with Session(engine) as db:
            row = db.get(Combination, cid)
            clamped_outbox = db.get(CombinationOutbox, clamped["eventId"])
            assert format_utc_seconds(row.last_save_occurred_at) == expected_iso
            assert clamped_outbox.payload["occurredAt"] == expected_iso
            assert format_utc_seconds(clamped_outbox.occurred_at) == expected_iso


@pytest.mark.asyncio
@pytest.mark.parametrize("failure_mode", ["503", "timeout"])
async def test_detail_keeps_saved_fallback_on_order_transient_failure(
    engine, completed, monkeypatch, failure_mode,
):
    from app.api.combination_details import current_products

    app = create_app(Settings(
        _env_file=None,
        db_password="test-only",
        trust_gateway=True,
        internal_key="internal-test",
        order_service_url="http://order-service:8086",
    ))

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        async def current(self, context, owner, reviews):
            return completed[2]

    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = lambda: Products()
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    calls = 0
    real_async_client = httpx.AsyncClient

    def order_handler(request: httpx.Request) -> httpx.Response:
        nonlocal calls
        calls += 1
        if failure_mode == "timeout":
            raise httpx.ReadTimeout("order timeout", request=request)
        return httpx.Response(503, json={
            "success": False,
            "data": None,
            "error": {
                "code": "SERVICE_UNAVAILABLE",
                "message": "잠시 후 다시 시도해 주세요.",
            },
        })

    monkeypatch.setattr(
        "app.api.combination_details.httpx.AsyncClient",
        lambda **kwargs: real_async_client(
            transport=httpx.MockTransport(order_handler), **kwargs,
        ),
    )

    path = f"/api/v1/combinations/{completed[1].combinationId}"
    async with real_async_client(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        saved = await client.put(
            path + "/saved",
            headers={
                "X-User-Id": "user-1",
                "Idempotency-Key": str(uuid4()),
                "If-Match": "1",
            },
            json={"saved": True},
        )
        assert saved.status_code == 200
        assert saved.json()["data"]["saved"] is True

        detail = await client.get(path, headers={"X-User-Id": "user-1"})
        assert detail.status_code == 200
        assert detail.json()["data"]["saved"] is True
        assert calls == 2  # retried once before falling back to context.saved


@pytest.mark.asyncio
@pytest.mark.parametrize(("status", "hidden"), [
    ("REJECTED", True), ("UNREVIEWED", False), ("APPROVED", False),
])
async def test_a_rejected_image_is_hidden_wherever_the_combination_goes(
    save_api, engine, completed, status, hidden
):
    class Products:
        async def current(self, *_):
            return completed[2]

    app, path, snapshot_path = save_api
    app.dependency_overrides[current_products] = Products
    url = "https://cdn.test/images/combination/dev/soup.png"
    with Session(engine) as db, db.begin():
        db.add(CardImage(
            id="soup", recipe_id="R1", scene="HOME", theme="", status=status, provider="gpu",
            s3_key="images/combination/dev/soup.png", prompt="p", created_at=1.0,
        ))
        row = db.query(Combination).one()
        row.context = {**row.context, "imageUrl": url}
    expected = None if hidden else url
    user = {"X-User-Id": "user-1"}
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test",
    ) as client:
        detail = await client.get(path, headers=user)
        snapshot = await client.get(
            snapshot_path, params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )
        with Session(engine) as db:  # Reading it changes nothing.
            assert db.query(Combination).one().context["imageUrl"] == url
        save = await client.put(
            path + "/saved", json={"saved": True},
            headers={**user, "Idempotency-Key": str(uuid4()), "If-Match": "1"},
        )
        renamed = await client.patch(
            path, json={"title": "새 이름"}, headers={**user, "If-Match": "1"}
        )
    assert [r.status_code for r in (detail, snapshot, save, renamed)] == [200] * 4
    assert detail.json()["data"]["imageUrl"] == expected
    assert snapshot.json()["data"]["imageUrl"] == expected
    with Session(engine) as db:  # Order gets the same from both later events.
        sent = db.query(CombinationOutbox).order_by(CombinationOutbox.occurred_at).all()
    later = [e.payload for e in sent if e.payload["action"] == "SAVE" or e.payload["version"] == 2]
    assert len(later) == 2
    assert {payload["imageUrl"] for payload in later} == {expected}


@pytest.mark.parametrize("include_allergy_names", [True, False])
def test_snapshot_compat_with_allergy_names_and_legacy_reviews(
    engine, completed, include_allergy_names
):
    cid = completed[1].combinationId
    with Session(engine) as db:
        row = store_completed_combination(db, "user-1", *completed)
        updated_reviews = []
        for review in row.product_reviews:
            item = {k: v for k, v in review.items() if k != "allergyNames"}
            if review["productId"] == "0001002":
                item["warnings"] = ["ALLERGY", "CANNOT_EAT"]
                if include_allergy_names:
                    item["allergyNames"] = ["땅콩", "우유"]
            elif review["productId"] == "0002001":
                item["warnings"] = ["CANNOT_EAT"]
                if include_allergy_names:
                    item["allergyNames"] = []
            elif include_allergy_names:
                item["allergyNames"] = []
            updated_reviews.append(item)
        row.product_reviews = updated_reviews
        db.commit()

        snapshot = combination_snapshot(db, cid, "user-1")
        assert len(snapshot.items) == 3
        assert snapshot.allergyWarningCount == 1
        assert snapshot.cannotEatWarningCount == 2
