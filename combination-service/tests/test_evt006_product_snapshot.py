"""Unit, SQLite, and real PostgreSQL 18 + Valkey/Redis integration tests for EVT-006."""

import asyncio
import json
import logging
import os
from datetime import UTC, datetime
from decimal import Decimal
from pathlib import Path
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from redis.asyncio import Redis
from sqlalchemy import create_engine, event, select, text
from sqlalchemy.exc import IntegrityError, OperationalError
from sqlalchemy.orm import sessionmaker

from app.core.config import Settings
from app.main import create_app
from app.models.product_snapshot import InboxEvent, ProductSnapshot
from app.services import event_consumer
from app.services.event_consumer import ProductChangedStreamConsumer
from app.services.product_changed_handler import (
    CONSUMER_NAME,
    InvalidEventError,
    ProductChangedHandler,
    parse_event_envelope,
    parse_product_changed_event,
)
from app.services.product_snapshot_repository import (
    DELETED_PRODUCT_FALLBACK_NAME,
    find_snapshot,
    find_snapshots,
)


def _envelope_fields(
    *,
    event_id: str | None = None,
    event_type: str = "ProductChanged",
    aggregate_type: str = "ProductBatch",
    aggregate_id: str = "batch-001",
    aggregate_revision: int = 1,
    schema_version: str = "1",
    occurred_at: str = "2026-12-29T05:00:00Z",
    payload: dict | str | None = None,
) -> dict[str, str]:
    eid = event_id or str(uuid4())
    if payload is None:
        payload_str = json.dumps(
            {
                "eventId": eid,
                "loadBatchId": aggregate_id,
                "catalogVersion": "cat-v2",
                "changedAt": "2026-12-29T14:00:00+09:00",
                "products": [_product_item("0005027", "CREATED", 1)],
            },
            ensure_ascii=False,
        )
    elif isinstance(payload, str):
        payload_str = payload
    else:
        payload_str = json.dumps(payload, ensure_ascii=False)
    return {
        "eventId": eid,
        "eventType": event_type,
        "aggregateType": aggregate_type,
        "aggregateId": aggregate_id,
        "aggregateRevision": str(aggregate_revision),
        "schemaVersion": schema_version,
        "occurredAt": occurred_at,
        "payload": payload_str,
    }


def _product_item(
    product_id: str,
    change_type: str,
    source_revision: int,
    *,
    name: str | None = "한우 불고기",
    price: float | str | None = 20000,
    discount_price: float | str | None = 18000,
    sold_out: bool | None = False,
    recommendable: bool | None = True,
    extra: dict | None = None,
) -> dict:
    item: dict = {
        "productId": product_id,
        "changeType": change_type,
        "sourceRevision": source_revision,
    }
    if change_type != "DELETED" or name is not None:
        item["name"] = name
    if change_type != "DELETED":
        item.update(
            {
                "brand": "태우한우",
                "department": "정육",
                "categoryId": "cat-meat",
                "categoryLeaf": "한우",
                "imageUrl": "https://img.example.com/beef.jpg",
                "productUrl": "https://shop.example.com/p/0005027",
                "unit": "200g",
                "price": price,
                "discountPrice": discount_price,
                "soldOut": sold_out,
                "recommendable": recommendable,
                "modeScope": "COOK",
                "semanticId": "sem_beef",
                "allergenLabels": [
                    {
                        "allergenCode": "BEEF",
                        "relationType": "CONTAINS",
                        "verificationStatus": "VERIFIED",
                    }
                ],
                "attributeIds": ["attr_korean", "attr_fresh"],
                "reviewCount": 120,
                "averageRating": "4.80",
            }
        )
    if extra:
        item.update(extra)
    return item


# ---------------------------------------------------------------------------
# Unit & SQLite tests
# ---------------------------------------------------------------------------


def test_created_updated_discount_fallback_and_deleted_tombstone_sqlite(engine):
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)

    # 1. CREATED with explicit discountPrice and leading-zero productId
    res1 = handler.handle_fields(
        _envelope_fields(
            event_id="evt-1",
            payload={
                "loadBatchId": "batch-1",
                "catalogVersion": "cat-v1",
                "changedAt": "2026-12-29T14:00:00+09:00",
                "products": [
                    _product_item("0005027", "CREATED", 1, price=20000, discount_price=18000),
                ],
            },
        )
    )
    assert (res1.duplicate, res1.applied, res1.skipped_stale) == (False, 1, 0)

    with sessions() as db:
        snap = find_snapshot(db, "0005027")
        assert snap is not None
        assert snap.product_id == "0005027"
        assert snap.name == "한우 불고기"
        assert snap.brand == "태우한우"
        assert snap.department == "정육"
        assert snap.category_id == "cat-meat"
        assert snap.category_leaf == "한우"
        assert snap.image_url == "https://img.example.com/beef.jpg"
        assert snap.product_url == "https://shop.example.com/p/0005027"
        assert snap.unit == "200g"
        assert snap.list_price_krw == Decimal("20000.00")
        assert snap.price_krw == Decimal("18000.00")
        assert snap.is_sold_out is False
        assert snap.recommendable is True
        assert snap.mode_scope == "COOK"
        assert snap.semantic_id == "sem_beef"
        assert snap.allergen_labels == [
            {
                "allergenCode": "BEEF",
                "relationType": "CONTAINS",
                "verificationStatus": "VERIFIED",
            }
        ]
        assert snap.attribute_ids == ["attr_korean", "attr_fresh"]
        assert snap.source_review_count == 120
        assert snap.source_average_rating == Decimal("4.80")
        assert snap.load_batch_id == "batch-1"
        assert snap.catalog_version == "cat-v1"
        assert snap.source_revision == 1
        assert snap.deleted_at is None

    # 2. UPDATED with discountPrice=None -> price_krw falls back to price, soldOut=True
    res2 = handler.handle_fields(
        _envelope_fields(
            event_id="evt-2",
            aggregate_revision=2,
            payload={
                "loadBatchId": "batch-2",
                "catalogVersion": "cat-v2",
                "changedAt": "2026-12-29T06:00:00Z",
                "products": [
                    _product_item(
                        "0005027",
                        "UPDATED",
                        2,
                        name="한우 불고기 (특선)",
                        price=22000,
                        discount_price=None,
                        sold_out=True,
                        recommendable=False,
                    )
                ],
            },
        )
    )
    assert (res2.duplicate, res2.applied, res2.skipped_stale) == (False, 1, 0)

    with sessions() as db:
        snap = find_snapshot(db, "0005027")
        assert snap is not None
        assert snap.name == "한우 불고기 (특선)"
        assert snap.list_price_krw == Decimal("22000.00")
        assert snap.price_krw == Decimal("22000.00")
        assert snap.is_sold_out is True
        assert snap.recommendable is False
        assert snap.source_revision == 2

    # 3. DELETED for existing product AND unknown product (tombstone insert)
    res3 = handler.handle_fields(
        _envelope_fields(
            event_id="evt-3",
            aggregate_revision=3,
            payload={
                "catalogVersion": "cat-v3",
                "changedAt": "2026-12-29T07:00:00Z",
                "products": [
                    _product_item("0005027", "DELETED", 4, name=None),
                    _product_item("0009999", "DELETED", 4, name=None),
                ],
            },
        )
    )
    assert (res3.duplicate, res3.applied, res3.skipped_stale) == (False, 2, 0)

    with sessions() as db:
        assert find_snapshot(db, "0005027") is None
        assert find_snapshots(db, ["0005027", "0009999"]) == {}
        all_snaps = find_snapshots(db, ["0005027", "0009999"], include_deleted=True)
        assert set(all_snaps) == {"0005027", "0009999"}
        assert all_snaps["0005027"].name == "한우 불고기 (특선)"
        assert all_snaps["0005027"].is_sold_out is True
        assert all_snaps["0005027"].recommendable is False
        assert all_snaps["0005027"].deleted_at is not None
        assert all_snaps["0009999"].name == DELETED_PRODUCT_FALLBACK_NAME
        assert all_snaps["0009999"].is_sold_out is True
        assert all_snaps["0009999"].recommendable is False
        assert all_snaps["0009999"].deleted_at is not None

    # 4. Out-of-order older UPDATED cannot resurrect tombstone
    res4 = handler.handle_fields(
        _envelope_fields(
            event_id="evt-4",
            aggregate_revision=4,
            payload={
                "catalogVersion": "cat-v2",
                "changedAt": "2026-12-29T06:30:00Z",
                "products": [
                    _product_item("0005027", "UPDATED", 3, price=15000, discount_price=14000),
                    _product_item("0009999", "UPDATED", 4, price=10000, discount_price=9000),
                ],
            },
        )
    )
    assert (res4.duplicate, res4.applied, res4.skipped_stale) == (False, 0, 2)
    with sessions() as db:
        assert find_snapshot(db, "0005027") is None
        assert find_snapshot(db, "0009999") is None

    # 5. Strictly newer UPDATED revives tombstone and clears deleted_at
    res5 = handler.handle_fields(
        _envelope_fields(
            event_id="evt-5",
            aggregate_revision=5,
            payload={
                "catalogVersion": "cat-v4",
                "changedAt": "2026-12-29T08:00:00Z",
                "products": [
                    _product_item(
                        "0005027",
                        "UPDATED",
                        5,
                        name="한우 불고기 재입고",
                        price=21000,
                        discount_price=19000,
                        sold_out=False,
                        recommendable=True,
                    ),
                ],
            },
        )
    )
    assert (res5.duplicate, res5.applied, res5.skipped_stale) == (False, 1, 0)
    with sessions() as db:
        revived = find_snapshot(db, "0005027")
        assert revived is not None
        assert revived.name == "한우 불고기 재입고"
        assert revived.price_krw == Decimal("19000.00")
        assert revived.is_sold_out is False
        assert revived.recommendable is True
        assert revived.deleted_at is None
        assert revived.source_revision == 5


def test_duplicate_event_id_and_stale_revision_guard_sqlite(engine):
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)

    first = handler.handle_fields(
        _envelope_fields(
            event_id="evt-dup",
            payload={
                "catalogVersion": "cat-v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [
                    _product_item("p1", "CREATED", 5, price=5000, discount_price=4500),
                    _product_item("p2", "CREATED", 1, price=1000, discount_price=900),
                ],
            },
        )
    )
    assert (first.duplicate, first.applied, first.skipped_stale) == (False, 2, 0)

    # Duplicate eventId ignored completely even with higher revision
    dup = handler.handle_fields(
        _envelope_fields(
            event_id="evt-dup",
            payload={
                "catalogVersion": "cat-v9",
                "changedAt": "2026-12-29T09:00:00Z",
                "products": [
                    _product_item("p1", "UPDATED", 99, price=99999, discount_price=99999),
                ],
            },
        )
    )
    assert (dup.duplicate, dup.applied, dup.skipped_stale) == (True, 0, 0)

    # New eventId: p1 has same revision (5 -> skipped), p2 has higher revision (2 -> applied)
    mixed = handler.handle_fields(
        _envelope_fields(
            event_id="evt-mixed",
            aggregate_revision=2,
            payload={
                "catalogVersion": "cat-v2",
                "changedAt": "2026-12-29T06:00:00Z",
                "products": [
                    _product_item("p1", "UPDATED", 5, price=100, discount_price=100),
                    _product_item("p2", "UPDATED", 2, price=2000, discount_price=1800, sold_out=True),
                ],
            },
        )
    )
    assert (mixed.duplicate, mixed.applied, mixed.skipped_stale) == (False, 1, 1)

    with sessions() as db:
        inbox_rows = db.scalars(select(InboxEvent)).all()
        assert len(inbox_rows) == 2
        assert {row.consumer_name for row in inbox_rows} == {CONSUMER_NAME}
        assert find_snapshot(db, "p1").price_krw == Decimal("4500.00")
        assert find_snapshot(db, "p2").price_krw == Decimal("1800.00")
        assert find_snapshot(db, "p2").is_sold_out is True


def test_mid_event_db_failure_rolls_back_entire_event_and_allows_retry_sqlite(engine, monkeypatch):
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)

    from app.services import product_changed_handler as mod

    real_upsert = mod.upsert_product_snapshot
    calls = 0

    def flaky_upsert(db, **kwargs):
        nonlocal calls
        calls += 1
        if calls == 2:
            raise OperationalError("INSERT", {}, Exception("simulated transient db failure"))
        return real_upsert(db, **kwargs)

    monkeypatch.setattr(mod, "upsert_product_snapshot", flaky_upsert)

    fields = _envelope_fields(
        event_id="evt-atomic",
        payload={
            "catalogVersion": "cat-v1",
            "changedAt": "2026-12-29T05:00:00Z",
            "products": [
                _product_item("p1", "CREATED", 1, price=1000, discount_price=900),
                _product_item("p2", "CREATED", 1, price=2000, discount_price=1800),
            ],
        },
    )

    with pytest.raises(OperationalError):
        handler.handle_fields(fields)

    # Both p1 AND inbox_event must be rolled back
    with sessions() as db:
        assert db.scalars(select(InboxEvent)).all() == []
        assert db.scalars(select(ProductSnapshot)).all() == []

    # Retrying the same eventId succeeds atomically
    monkeypatch.setattr(mod, "upsert_product_snapshot", real_upsert)
    result = handler.handle_fields(fields)
    assert (result.duplicate, result.applied, result.skipped_stale) == (False, 2, 0)
    with sessions() as db:
        assert len(db.scalars(select(InboxEvent)).all()) == 1
        assert set(find_snapshots(db, ["p1", "p2"])) == {"p1", "p2"}


@pytest.mark.parametrize(
    ("mutator", "match"),
    [
        (lambda f: f.pop("eventId"), "eventId"),
        (lambda f: f.update({"eventType": "  "}), "eventType"),
        (lambda f: f.update({"aggregateRevision": "not-an-int"}), "aggregateRevision"),
        (lambda f: f.update({"occurredAt": "2026-12-29T05:00:00"}), "타임존"),
        (lambda f: f.update({"payload": "{"}), "JSON"),
        (lambda f: f.update({"payload": "[1,2]"}), "JSON"),
    ],
)
def test_invalid_envelope_rejected(mutator, match):
    fields = _envelope_fields()
    mutator(fields)
    with pytest.raises(InvalidEventError, match=match):
        parse_event_envelope(fields)


@pytest.mark.parametrize(
    ("payload", "match"),
    [
        ({"catalogVersion": "v1", "changedAt": "2026-12-29T05:00:00Z", "products": []}, "products"),
        ({"catalogVersion": "", "changedAt": "2026-12-29T05:00:00Z", "products": [_product_item("p1", "CREATED", 1)]}, "catalogVersion"),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "invalid-time",
                "products": [_product_item("p1", "CREATED", 1)],
            },
            "changedAt",
        ),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "UNKNOWN", 1)],
            },
            "changeType",
        ),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "CREATED", -1)],
            },
            "sourceRevision",
        ),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "CREATED", True)],
            },
            "sourceRevision",
        ),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "CREATED", 1, name="   ")],
            },
            "name",
        ),
        (
            {
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "UPDATED", 1, price=-100)],
            },
            "price",
        ),
        (
            {
                "eventId": "different-event-id",
                "catalogVersion": "v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p1", "CREATED", 1)],
            },
            "불일치",
        ),
    ],
)
def test_invalid_payload_rejected(payload, match):
    envelope = parse_event_envelope(_envelope_fields(event_id="evt-fixed", payload=payload))
    with pytest.raises(InvalidEventError, match=match):
        parse_product_changed_event(envelope)


def test_changed_at_falls_back_to_envelope_occurred_at():
    envelope = parse_event_envelope(
        _envelope_fields(
            event_id="evt-fallback-time",
            occurred_at="2026-12-29T12:34:56Z",
            payload={
                "catalogVersion": "v1",
                "products": [_product_item("p1", "CREATED", 1)],
            },
        )
    )
    parsed = parse_product_changed_event(envelope)
    assert parsed.changed_at == datetime(2026, 12, 29, 12, 34, 56, tzinfo=UTC)


@pytest.mark.asyncio
async def test_consumer_unit_schema_error_unknown_event_and_retries(engine):
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)
    fake_redis = AsyncMock()
    fake_redis.xpending_range.return_value = [{"times_delivered": 1}]
    now = [100.0]

    consumer = ProductChangedStreamConsumer(
        fake_redis,
        handler,
        max_attempts=2,
        unknown_hold_seconds=30.0,
        ignored_types=frozenset({"IgnoredType"}),
        clock=lambda: now[0],
    )

    # 1. Trimmed message (empty fields) -> ACK only, no dead-letter
    assert await consumer._process_message("1-0", {}) is True
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "1-0")
    fake_redis.xadd.assert_not_awaited()

    # 2. Ignored eventType -> immediate ACK, no dead-letter
    fake_redis.reset_mock()
    assert await consumer._process_message("2-0", {"eventType": "IgnoredType", "payload": "{}"}) is True
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "2-0")
    fake_redis.xadd.assert_not_awaited()

    # 3. Unknown eventType -> held pending until unknown_hold_seconds expires, then dead + ACK
    fake_redis.reset_mock()
    unknown_fields = {"eventType": "FutureEvent", "payload": "{}"}
    assert await consumer._process_message("3-0", unknown_fields) is True
    fake_redis.xack.assert_not_awaited()
    fake_redis.xadd.assert_not_awaited()

    now[0] = 131.0
    assert await consumer._process_message("3-0", unknown_fields) is True
    fake_redis.xadd.assert_awaited_once()
    dead_args = fake_redis.xadd.await_args
    assert dead_args.args[0] == "catalog-events:combination-service:dead"
    assert dead_args.args[1]["originalId"] == "3-0"
    assert dead_args.kwargs == {"maxlen": 1000, "approximate": True}
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "3-0")

    # 4. Schema error -> immediate dead-letter + ACK
    fake_redis.reset_mock()
    bad_fields = _envelope_fields(payload="{bad-json")
    assert await consumer._process_message("4-0", bad_fields) is True
    fake_redis.xadd.assert_awaited_once()
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "4-0")

    # 5. Permanent non-unique constraint violation -> immediate dead-letter + ACK
    fake_redis.reset_mock()
    constraint_handler = Mock()
    constraint_handler.expected_event_type = "ProductChanged"
    constraint_handler.handle_envelope.side_effect = IntegrityError(
        "INSERT", {}, Exception("CHECK constraint failed: ck_source_revision")
    )
    consumer_constraint = ProductChangedStreamConsumer(
        fake_redis, constraint_handler, max_attempts=3, clock=lambda: now[0]
    )
    assert await consumer_constraint._process_message("4-1", _envelope_fields()) is True
    fake_redis.xadd.assert_awaited_once()
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "4-1")

    # 6. Non-outage unexpected failure -> kept pending on attempt 1, dead-letter + ACK on attempt 2
    fake_redis.reset_mock()
    failing_handler = Mock()
    failing_handler.expected_event_type = "ProductChanged"
    failing_handler.handle_envelope.side_effect = RuntimeError("sensitive_row_value_must_not_leak")
    consumer_fail = ProductChangedStreamConsumer(
        fake_redis,
        failing_handler,
        max_attempts=2,
        clock=lambda: now[0],
    )
    valid_fields = _envelope_fields()
    fake_redis.xpending_range.return_value = [{"times_delivered": 1}]
    assert await consumer_fail._process_message("5-0", valid_fields) is False
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_not_awaited()

    fake_redis.xpending_range.return_value = [{"times_delivered": 2}]
    assert await consumer_fail._process_message("5-0", valid_fields) is True
    fake_redis.xadd.assert_awaited_once()
    dead_payload = fake_redis.xadd.await_args.args[1]
    assert dead_payload["originalId"] == "5-0"
    assert "RuntimeError" in dead_payload["error"]
    assert "sensitive_row_value_must_not_leak" not in dead_payload["error"]
    fake_redis.xack.assert_awaited_with("catalog-events", "combination-service", "5-0")


@pytest.mark.asyncio
async def test_db_outage_retried_beyond_max_attempts_without_dead_letter_and_recovers(engine):
    """Finding 1: DB outage must never count toward max_attempts or dead-letter/ACK."""
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    real_handler = ProductChangedHandler(sessions)
    fake_redis = AsyncMock()
    outage_remaining = [7]

    class FlakyOutageHandler:
        expected_event_type = "ProductChanged"

        def handle_envelope(self, envelope):
            if outage_remaining[0] > 0:
                outage_remaining[0] -= 1
                raise OperationalError("CONNECT", {}, Exception("connection refused"))
            return real_handler.handle_envelope(envelope)

    consumer = ProductChangedStreamConsumer(
        fake_redis,
        FlakyOutageHandler(),
        max_attempts=5,
    )
    fields_1 = _envelope_fields(
        event_id="evt-outage-1",
        payload={
            "catalogVersion": "cat-v1",
            "changedAt": "2026-12-29T05:00:00Z",
            "products": [_product_item("p-outage-1", "CREATED", 1, price=1000, discount_price=900)],
        },
    )
    fields_2 = _envelope_fields(
        event_id="evt-outage-2",
        payload={
            "catalogVersion": "cat-v1",
            "changedAt": "2026-12-29T05:01:00Z",
            "products": [_product_item("p-outage-2", "CREATED", 1, price=2000, discount_price=1800)],
        },
    )
    fake_redis.xreadgroup.return_value = [("catalog-events", [("1-0", fields_1), ("2-0", fields_2)])]

    # 7 consecutive DB outages (> max_attempts=5): never dead-lettered, never ACKed, no overtaking
    for _ in range(7):
        with pytest.raises(OperationalError):
            await consumer.read_new(block_ms=10)
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_not_awaited()
    assert consumer._attempts == {}
    with sessions() as db:
        assert find_snapshots(db, ["p-outage-1", "p-outage-2"]) == {}

    # 8th attempt after DB recovery: both events committed in order and ACKed
    assert await consumer.read_new(block_ms=10) == 2
    fake_redis.xadd.assert_not_awaited()
    assert fake_redis.xack.await_count == 2
    with sessions() as db:
        found = find_snapshots(db, ["p-outage-1", "p-outage-2"])
        assert set(found) == {"p-outage-1", "p-outage-2"}


@pytest.mark.asyncio
async def test_xautoclaim_advances_cursor_past_empty_page_to_reclaim_trailing_pending(engine):
    """Finding 2: XAUTOCLAIM empty page with non-zero next cursor must continue scanning."""
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)
    fake_redis = AsyncMock()
    trailing_fields = {
        k.encode("utf-8"): v.encode("utf-8")
        for k, v in _envelope_fields(
            event_id="evt-trailing",
            payload={
                "catalogVersion": "cat-v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p-trailing", "CREATED", 1, price=3000, discount_price=2700)],
            },
        ).items()
    }
    fake_redis.xautoclaim.side_effect = [
        (b"101-0", [], []),
        (b"202-0", [], []),
        (b"0-0", [(b"202-0", trailing_fields)], []),
    ]

    consumer = ProductChangedStreamConsumer(fake_redis, handler, batch_size=2)
    processed = await consumer.reclaim_idle_pending()
    assert processed == 1
    assert [call.kwargs["start_id"] for call in fake_redis.xautoclaim.await_args_list] == [
        "0-0",
        "101-0",
        "202-0",
    ]
    fake_redis.xack.assert_awaited_once_with("catalog-events", "combination-service", "202-0")
    with sessions() as db:
        snap = find_snapshot(db, "p-trailing")
        assert snap is not None and snap.price_krw == Decimal("2700.00")

    # Cycle guard: repeated stagnant cursor exits cleanly without hanging
    fake_redis.reset_mock()
    fake_redis.xautoclaim.side_effect = [(b"101-0", [], []), (b"101-0", [], [])]
    assert await consumer.reclaim_idle_pending() == 0
    assert fake_redis.xautoclaim.await_count == 2


@pytest.mark.asyncio
async def test_restart_xpending_delivery_count_not_double_counted():
    """In-memory failure counting ignores inflated XPENDING times_delivered and dead-letters on 5th failure."""
    fake_redis = AsyncMock()
    failing_handler = Mock()
    failing_handler.expected_event_type = "ProductChanged"
    failing_handler.handle_envelope.side_effect = RuntimeError("handler bug")

    valid_fields = _envelope_fields(event_id="evt-restart-4")
    fake_redis.xreadgroup.side_effect = [
        [(b"catalog-events", [(b"10-0", valid_fields)])],
        [],
    ]
    fake_redis.xpending_range.return_value = [{"times_delivered": 10}]

    consumer = ProductChangedStreamConsumer(fake_redis, failing_handler, max_attempts=5)
    assert await consumer.recover_pending() == 1
    assert consumer._attempts["10-0"] == 1
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_not_awaited()

    fake_redis.xautoclaim.return_value = (b"0-0", [(b"10-0", valid_fields)], [])
    for expected in range(2, 5):
        assert await consumer.reclaim_idle_pending() == 1
        assert consumer._attempts["10-0"] == expected
        fake_redis.xadd.assert_not_awaited()
        fake_redis.xack.assert_not_awaited()

    # 5th non-outage failure hits max_attempts=5 -> dead-lettered + ACKed
    assert await consumer.reclaim_idle_pending() == 1
    fake_redis.xadd.assert_awaited_once()
    fake_redis.xack.assert_awaited_once_with("catalog-events", "combination-service", "10-0")
    fake_redis.xpending_range.assert_not_awaited()


@pytest.mark.asyncio
async def test_outages_then_single_non_outage_error_recovers_and_persistent_error_dead_letters(
    engine,
):
    """Outage retries (6x) + 1 non-outage error must NOT dead-letter; recovery succeeds and 5x error dead-letters."""
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    real_handler = ProductChangedHandler(sessions)
    fake_redis = AsyncMock()
    fake_redis.xpending_range.return_value = [{"times_delivered": 7}]

    stage = {"mode": "outage"}

    class FlakyCatalogHandler:
        expected_event_type = "ProductChanged"

        def handle_envelope(self, envelope):
            if stage["mode"] == "outage":
                raise OperationalError("SELECT 1", {}, Exception("db unreachable"))
            if stage["mode"] == "non_outage":
                raise RuntimeError("transient handler error")
            return real_handler.handle_envelope(envelope)

    consumer = ProductChangedStreamConsumer(
        fake_redis,
        FlakyCatalogHandler(),  # type: ignore[arg-type]
        max_attempts=5,
    )
    fields = _envelope_fields(
        event_id="evt-outage-then-err",
        payload={
            "catalogVersion": "cat-v1",
            "changedAt": "2026-12-29T05:00:00Z",
            "products": [_product_item("p-outage-mix", "CREATED", 1, price=4000, discount_price=3600)],
        },
    )

    # 1. Six consecutive DB outages (> max_attempts=5) do not increment attempts.
    for _ in range(6):
        with pytest.raises(OperationalError):
            await consumer._process_message("11-0", fields)
    assert consumer._attempts == {}
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_not_awaited()

    # 2. A single non-outage error counts as 1/5 (NOT dead-lettered despite 6 prior outages).
    stage["mode"] = "non_outage"
    assert await consumer._process_message("11-0", fields) is False
    assert consumer._attempts["11-0"] == 1
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_not_awaited()

    # 3. Recovery persists snapshot and ACKs cleanly.
    stage["mode"] = "ok"
    assert await consumer._process_message("11-0", fields) is True
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_awaited_once_with("catalog-events", "combination-service", "11-0")
    with sessions() as db:
        snap = find_snapshot(db, "p-outage-mix")
        assert snap is not None and snap.price_krw == Decimal("3600.00")

    # 4. A persistently failing non-outage event still dead-letters on max_attempts (5th failure).
    fake_redis.reset_mock()
    stage["mode"] = "non_outage"
    bad_fields = _envelope_fields(event_id="evt-persist-err")
    for expected in range(1, 5):
        assert await consumer._process_message("12-0", bad_fields) is False
        assert consumer._attempts["12-0"] == expected
        fake_redis.xadd.assert_not_awaited()
        fake_redis.xack.assert_not_awaited()
    assert await consumer._process_message("12-0", bad_fields) is True
    fake_redis.xadd.assert_awaited_once()
    fake_redis.xack.assert_awaited_once_with("catalog-events", "combination-service", "12-0")
    fake_redis.xpending_range.assert_not_awaited()


@pytest.mark.asyncio
async def test_custom_event_type_setting_does_not_conflict_with_handler(engine):
    """Finding 4: Non-default eventType works across consumer and handler without conflict."""
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    custom_type = "ProductChangedV2"
    handler = ProductChangedHandler(sessions, expected_event_type=custom_type)
    fake_redis = AsyncMock()
    consumer = ProductChangedStreamConsumer(fake_redis, handler, event_type=custom_type)

    fields = _envelope_fields(
        event_id="evt-custom-type",
        event_type=custom_type,
        payload={
            "catalogVersion": "cat-v2",
            "changedAt": "2026-12-29T05:00:00Z",
            "products": [_product_item("p-custom", "CREATED", 1, price=5000, discount_price=4500)],
        },
    )
    assert await consumer._process_message("1-0", fields) is True
    fake_redis.xadd.assert_not_awaited()
    fake_redis.xack.assert_awaited_once_with("catalog-events", "combination-service", "1-0")
    with sessions() as db:
        snap = find_snapshot(db, "p-custom")
        assert snap is not None and snap.price_krw == Decimal("4500.00")


@pytest.mark.asyncio
async def test_non_utf8_stream_entry_isolated_without_stopping_batch(engine):
    """Finding 5A: Non-UTF-8 raw bytes are dead-lettered per message; valid entries continue."""
    sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
    handler = ProductChangedHandler(sessions)
    fake_redis = AsyncMock()
    consumer = ProductChangedStreamConsumer(fake_redis, handler)

    bad_raw = {
        b"eventId": b"evt-bad-utf8",
        b"eventType": b"ProductChanged",
        b"payload": b"\xff\xfe\x80",
    }
    good_raw = {
        k.encode("utf-8"): v.encode("utf-8")
        for k, v in _envelope_fields(
            event_id="evt-after-bad-utf8",
            payload={
                "catalogVersion": "cat-v1",
                "changedAt": "2026-12-29T05:00:00Z",
                "products": [_product_item("p-after-utf8", "CREATED", 1, price=1200, discount_price=1000)],
            },
        ).items()
    }
    fake_redis.xreadgroup.return_value = [
        (b"catalog-events", [(b"1-0", bad_raw), (b"2-0", good_raw)])
    ]

    assert await consumer.read_new(block_ms=10) == 2
    fake_redis.xadd.assert_awaited_once()
    dead_fields = fake_redis.xadd.await_args.args[1]
    assert dead_fields["originalId"] == "1-0"
    assert "UTF-8" in dead_fields["error"]
    assert fake_redis.xack.await_count == 2
    with sessions() as db:
        snap = find_snapshot(db, "p-after-utf8")
        assert snap is not None and snap.price_krw == Decimal("1000.00")


def test_lifespan_observes_and_logs_background_consumer_exception(monkeypatch, caplog):
    """Finding 5B: Unhandled background consumer task exception is logged and observable."""

    async def crashing_consumer(_settings):
        raise RuntimeError("simulated consumer startup crash")

    monkeypatch.setattr("app.main.consume_catalog_events", crashing_consumer)
    app = create_app(
        Settings(
            _env_file=None,
            db_password="test",
            llm_mode="mock",
            redis_url="redis://127.0.0.1:56379/0",
        )
    )
    with caplog.at_level(logging.ERROR, logger="app.main"), TestClient(app) as client:
        assert client.get("/health").status_code == 200
    assert isinstance(app.state.event_consumer_error, RuntimeError)
    assert "simulated consumer startup crash" in str(app.state.event_consumer_error)
    assert any(
        "evt006-catalog-consumer" in rec.message and rec.levelno == logging.ERROR
        for rec in caplog.records
    )


def test_lifespan_skips_consumer_without_redis_config_or_when_disabled(monkeypatch):
    calls = 0

    async def fake_consumer(_settings):
        nonlocal calls
        calls += 1

    monkeypatch.setattr("app.main.consume_catalog_events", fake_consumer)

    # Default test settings without explicit Redis configuration -> consumer not started
    app_default = create_app(Settings(_env_file=None, db_password="test", llm_mode="mock"))
    with TestClient(app_default) as client:
        assert client.get("/health").status_code == 200
    assert calls == 0

    # Explicit EVENT_CONSUMER_ENABLED=false suppresses consumer even when REDIS_URL is set
    app_disabled = create_app(
        Settings(
            _env_file=None,
            db_password="test",
            llm_mode="mock",
            redis_url="redis://127.0.0.1:56379/0",
            event_consumer_enabled=False,
        )
    )
    with TestClient(app_disabled) as client:
        assert client.get("/health").status_code == 200
    assert calls == 0

    # Explicit REDIS_URL starts consumer cleanly via lifespan
    app_enabled = create_app(
        Settings(
            _env_file=None,
            db_password="test",
            llm_mode="mock",
            redis_url="redis://127.0.0.1:56379/0",
        )
    )
    with TestClient(app_enabled) as client:
        assert client.get("/health").status_code == 200
    assert calls == 1


# ---------------------------------------------------------------------------
# Real PostgreSQL 18 + Valkey/Redis integration tests
# ---------------------------------------------------------------------------


@pytest.fixture
def pg_redis_env():
    pg_url = os.environ.get("GENERATION_TEST_DATABASE_URL")
    redis_url = os.environ.get("EVT006_TEST_REDIS_URL")
    if not pg_url or not redis_url:
        if os.environ.get("EVT006_REQUIRE_INTEGRATION") == "1":
            pytest.fail(
                "GENERATION_TEST_DATABASE_URL and EVT006_TEST_REDIS_URL are required "
                "when EVT006_REQUIRE_INTEGRATION=1"
            )
        pytest.skip("PostgreSQL 18 + Redis/Valkey integration environment not configured")

    schema = "evt006_test_" + uuid4().hex
    stream = f"catalog-events-{uuid4().hex[:8]}"
    group = "combination-service"
    dead_stream = f"{stream}:{group}:dead"

    admin = create_engine(pg_url)
    if admin.dialect.name != "postgresql":
        pytest.fail("PostgreSQL required for EVT-006 integration test")

    with admin.begin() as conn:
        conn.execute(text(f"CREATE SCHEMA {schema}"))
    engine = create_engine(pg_url, connect_args={"options": f"-csearch_path={schema}"})
    ddl_path = Path(__file__).parents[1] / "migrations" / "013_product_snapshot_inbox.sql"
    ddl = ddl_path.read_text(encoding="utf-8").replace("combination.", f"{schema}.")
    try:
        with engine.begin() as conn:
            conn.exec_driver_sql(ddl)
        sessions = sessionmaker(bind=engine, autocommit=False, autoflush=False)
        yield {
            "engine": engine,
            "sessions": sessions,
            "schema": schema,
            "pg_url": pg_url,
            "redis_url": redis_url,
            "stream": stream,
            "group": group,
            "dead_stream": dead_stream,
        }
    finally:
        async def _cleanup_redis():
            r = Redis.from_url(redis_url, decode_responses=True)
            try:
                await r.delete(stream, dead_stream)
            finally:
                await r.aclose()

        asyncio.run(_cleanup_redis())
        engine.dispose()
        with admin.begin() as conn:
            conn.execute(text(f"DROP SCHEMA {schema} CASCADE"))
        admin.dispose()


@pytest.mark.asyncio
async def test_pg_redis_created_updated_deleted_duplicate_and_stale_revision(pg_redis_env):
    sessions = pg_redis_env["sessions"]
    stream = pg_redis_env["stream"]
    group = pg_redis_env["group"]
    dead_stream = pg_redis_env["dead_stream"]
    redis = Redis.from_url(pg_redis_env["redis_url"], decode_responses=True)
    try:
        consumer = ProductChangedStreamConsumer(
            redis,
            ProductChangedHandler(sessions),
            stream=stream,
            group=group,
            block_ms=50,
            claim_idle_ms=50,
        )
        await consumer.ensure_group()

        # 1. CREATED
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-1",
                payload={
                    "loadBatchId": "batch-pg-1",
                    "catalogVersion": "cat-v1",
                    "changedAt": "2026-12-29T14:00:00+09:00",
                    "products": [
                        _product_item("0001001", "CREATED", 1, price=3000, discount_price=2500),
                        _product_item("0001002", "CREATED", 5, price=5000, discount_price=4800),
                    ],
                },
            ),
        )
        # 2. Duplicate eventId (must be ignored even with higher revision)
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-1",
                payload={
                    "catalogVersion": "cat-v9",
                    "changedAt": "2026-12-29T15:00:00+09:00",
                    "products": [
                        _product_item("0001001", "UPDATED", 99, price=99999, discount_price=99999),
                    ],
                },
            ),
        )
        # 3. UPDATED (0001001 discountPrice=None -> fallback to price, soldOut=True;
        #             0001002 equal revision 5 -> stale ignored)
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-2",
                aggregate_revision=2,
                payload={
                    "catalogVersion": "cat-v2",
                    "changedAt": "2026-12-29T06:00:00Z",
                    "products": [
                        _product_item(
                            "0001001",
                            "UPDATED",
                            2,
                            price=3200,
                            discount_price=None,
                            sold_out=True,
                        ),
                        _product_item("0001002", "UPDATED", 5, price=100, discount_price=100),
                    ],
                },
            ),
        )
        # 4. DELETED existing (0001001 rev 3) + unknown tombstone (0009999 rev 3)
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-3",
                aggregate_revision=3,
                payload={
                    "catalogVersion": "cat-v3",
                    "changedAt": "2026-12-29T07:00:00Z",
                    "products": [
                        _product_item("0001001", "DELETED", 3, name=None),
                        _product_item("0009999", "DELETED", 3, name=None),
                    ],
                },
            ),
        )
        # 5. Stale UPDATED (rev 2) must NOT revive tombstone
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-4",
                aggregate_revision=4,
                payload={
                    "catalogVersion": "cat-v2",
                    "changedAt": "2026-12-29T06:30:00Z",
                    "products": [
                        _product_item("0001001", "UPDATED", 2, price=1000, discount_price=900),
                        _product_item("0009999", "UPDATED", 2, price=1000, discount_price=900),
                    ],
                },
            ),
        )

        assert await consumer.poll_once(block_ms=50) == 5
        pending = await redis.xpending(stream, group)
        assert pending["pending"] == 0
        assert await redis.xlen(dead_stream) == 0

        with sessions() as db:
            assert len(db.scalars(select(InboxEvent)).all()) == 4
            s1 = find_snapshot(db, "0001001", include_deleted=True)
            s2 = find_snapshot(db, "0001002")
            s9 = find_snapshot(db, "0009999", include_deleted=True)
            assert s1 is not None and s1.deleted_at is not None
            assert s1.is_sold_out is True and s1.recommendable is False
            assert s1.price_krw == Decimal("3200.00") and s1.list_price_krw == Decimal("3200.00")
            assert s2 is not None and s2.price_krw == Decimal("4800.00") and s2.source_revision == 5
            assert s9 is not None and s9.deleted_at is not None
            assert s9.name == DELETED_PRODUCT_FALLBACK_NAME
            assert s9.is_sold_out is True and s9.recommendable is False
    finally:
        await redis.aclose()


@pytest.mark.asyncio
async def test_pg_redis_mid_event_failure_rolls_back_and_xautoclaim_recovers(pg_redis_env):
    engine = pg_redis_env["engine"]
    sessions = pg_redis_env["sessions"]
    stream = pg_redis_env["stream"]
    group = pg_redis_env["group"]
    dead_stream = pg_redis_env["dead_stream"]
    redis = Redis.from_url(pg_redis_env["redis_url"], decode_responses=True)

    should_fail = [True]
    insert_count = [0]

    def inject_mid_event_failure(conn, cursor, statement, parameters, context, executemany):
        if should_fail[0] and "INSERT INTO product_snapshot" in statement:
            insert_count[0] += 1
            if insert_count[0] == 2:
                raise RuntimeError("transient mid-batch db error")

    event.listen(engine, "before_cursor_execute", inject_mid_event_failure)
    try:
        consumer = ProductChangedStreamConsumer(
            redis,
            ProductChangedHandler(sessions),
            stream=stream,
            group=group,
            max_attempts=3,
            claim_idle_ms=60,
            block_ms=50,
        )
        await consumer.ensure_group()
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-atomic",
                payload={
                    "catalogVersion": "cat-v1",
                    "changedAt": "2026-12-29T05:00:00Z",
                    "products": [
                        _product_item("p-first", "CREATED", 1, price=1000, discount_price=900),
                        _product_item("p-second", "CREATED", 1, price=2000, discount_price=1800),
                    ],
                },
            ),
        )

        # First attempt fails on 2nd product -> full rollback & pending kept (not ACKed)
        await consumer.poll_once(block_ms=50)
        pending = await redis.xpending(stream, group)
        assert pending["pending"] == 1
        assert await redis.xlen(dead_stream) == 0
        with sessions() as db:
            assert db.scalars(select(InboxEvent)).all() == []
            assert db.scalars(select(ProductSnapshot)).all() == []

        # Recover DB, wait past claim_idle_ms -> XAUTOCLAIM retries and succeeds atomically
        should_fail[0] = False
        await asyncio.sleep(0.1)
        reclaimed = await consumer.reclaim_idle_pending()
        assert reclaimed == 1
        pending = await redis.xpending(stream, group)
        assert pending["pending"] == 0
        assert await redis.xlen(dead_stream) == 0
        with sessions() as db:
            assert len(db.scalars(select(InboxEvent)).all()) == 1
            assert set(find_snapshots(db, ["p-first", "p-second"])) == {"p-first", "p-second"}
    finally:
        event.remove(engine, "before_cursor_execute", inject_mid_event_failure)
        await redis.aclose()


@pytest.mark.asyncio
async def test_pg_redis_schema_dead_letter_retry_exhaustion_and_unknown_event(pg_redis_env):
    sessions = pg_redis_env["sessions"]
    stream = pg_redis_env["stream"]
    group = pg_redis_env["group"]
    dead_stream = pg_redis_env["dead_stream"]
    redis = Redis.from_url(pg_redis_env["redis_url"], decode_responses=True)
    try:
        # Part A: Schema errors immediately dead-lettered + valid event still processed
        consumer = ProductChangedStreamConsumer(
            redis,
            ProductChangedHandler(sessions),
            stream=stream,
            group=group,
            max_attempts=3,
            claim_idle_ms=50,
            unknown_hold_seconds=0.15,
            ignored_types=frozenset({"IgnoredCatalogEvent"}),
            block_ms=50,
        )
        await consumer.ensure_group()

        await redis.xadd(stream, {"eventType": "ProductChanged", "payload": "{}"})
        await redis.xadd(stream, _envelope_fields(event_id="evt-bad-json", payload="{"))
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-empty-products",
                payload={"catalogVersion": "v1", "changedAt": "2026-12-29T05:00:00Z", "products": []},
            ),
        )
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-partial-bad",
                payload={
                    "catalogVersion": "v1",
                    "changedAt": "2026-12-29T05:00:00Z",
                    "products": [
                        _product_item("p-should-not-save", "CREATED", 1),
                        {"productId": "p-missing-name", "changeType": "CREATED", "sourceRevision": 1},
                    ],
                },
            ),
        )
        # Ignored + Unknown + Valid
        await redis.xadd(stream, {"eventType": "IgnoredCatalogEvent", "payload": "{}"})
        await redis.xadd(stream, {"eventType": "UnknownFutureEvent", "payload": "{}"})
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-ok",
                payload={
                    "catalogVersion": "cat-v1",
                    "changedAt": "2026-12-29T05:00:00Z",
                    "products": [_product_item("p-ok", "CREATED", 1, price=1500, discount_price=1200)],
                },
            ),
        )

        await consumer.poll_once(block_ms=50)
        # 4 invalid -> dead immediately; 1 ignored -> ACK; 1 ok -> applied + ACK; 1 unknown -> pending
        assert await redis.xlen(dead_stream) == 4
        pending = await redis.xpending(stream, group)
        assert pending["pending"] == 1
        with sessions() as db:
            assert [r.product_id for r in db.scalars(select(ProductSnapshot)).all()] == ["p-ok"]
            assert [r.event_id for r in db.scalars(select(InboxEvent)).all()] == ["evt-ok"]

        # Wait past unknown_hold_seconds -> unknown event dead-lettered + ACKed via XAUTOCLAIM
        await asyncio.sleep(0.2)
        await consumer.reclaim_idle_pending()
        assert await redis.xlen(dead_stream) == 5
        assert (await redis.xpending(stream, group))["pending"] == 0

        # Part B: Non-outage unexpected failure exceeds max_attempts -> dead-lettered + ACKed
        always_fail = Mock()
        always_fail.expected_event_type = "ProductChanged"
        always_fail.handle_envelope.side_effect = RuntimeError("bug_detail_must_not_leak")
        retry_consumer = ProductChangedStreamConsumer(
            redis,
            always_fail,
            stream=stream,
            group=group,
            max_attempts=3,
            claim_idle_ms=40,
            block_ms=50,
        )
        await redis.xadd(stream, _envelope_fields(event_id="evt-unexpected-exhaust"))
        # Attempt 1 via XREADGROUP >
        await retry_consumer.read_new(block_ms=50)
        assert (await redis.xpending(stream, group))["pending"] == 1
        assert await redis.xlen(dead_stream) == 5

        # Attempt 2 via XAUTOCLAIM
        await asyncio.sleep(0.06)
        await retry_consumer.reclaim_idle_pending()
        assert (await redis.xpending(stream, group))["pending"] == 1
        assert await redis.xlen(dead_stream) == 5

        # Attempt 3 via XAUTOCLAIM -> hits max_attempts=3 -> dead-letter + ACK
        await asyncio.sleep(0.06)
        await retry_consumer.reclaim_idle_pending()
        assert (await redis.xpending(stream, group))["pending"] == 0
        assert await redis.xlen(dead_stream) == 6
        dead_entries = await redis.xrange(dead_stream)
        last_dead = dead_entries[-1][1]
        assert last_dead["eventId"] == "evt-unexpected-exhaust"
        assert "originalId" in last_dead
        assert "RuntimeError" in last_dead["error"]
        assert "bug_detail_must_not_leak" not in last_dead["error"]

        # Part C: DB outage (> max_attempts=3) stays pending, never dead-lettered, recovers cleanly
        real_handler = ProductChangedHandler(sessions)
        outage_count = [6]

        class OutageThenRecoverHandler:
            expected_event_type = "ProductChanged"

            def handle_envelope(self, envelope):
                if outage_count[0] > 0:
                    outage_count[0] -= 1
                    raise OperationalError("CONNECT", {}, Exception("connection refused"))
                return real_handler.handle_envelope(envelope)

        outage_consumer = ProductChangedStreamConsumer(
            redis,
            OutageThenRecoverHandler(),
            stream=stream,
            group=group,
            max_attempts=3,
            claim_idle_ms=30,
            block_ms=50,
        )
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pg-outage-survive",
                payload={
                    "catalogVersion": "cat-v1",
                    "changedAt": "2026-12-29T05:00:00Z",
                    "products": [
                        _product_item("p-outage-pg", "CREATED", 1, price=8000, discount_price=7200)
                    ],
                },
            ),
        )
        # 1st attempt via XREADGROUP > + 5 retries via XAUTOCLAIM = 6 failures (> max_attempts=3)
        with pytest.raises(OperationalError):
            await outage_consumer.read_new(block_ms=50)
        for _ in range(5):
            await asyncio.sleep(0.04)
            with pytest.raises(OperationalError):
                await outage_consumer.reclaim_idle_pending()
        assert (await redis.xpending(stream, group))["pending"] == 1
        assert await redis.xlen(dead_stream) == 6

        # DB recovers -> 7th attempt succeeds, commits to PG18, ACKs cleanly
        await asyncio.sleep(0.04)
        assert await outage_consumer.reclaim_idle_pending() == 1
        assert (await redis.xpending(stream, group))["pending"] == 0
        assert await redis.xlen(dead_stream) == 6
        with sessions() as db:
            recovered = find_snapshot(db, "p-outage-pg")
            assert recovered is not None and recovered.price_krw == Decimal("7200.00")
    finally:
        await redis.aclose()


@pytest.mark.asyncio
async def test_pg_redis_restart_recovery_and_lifespan_background_consumer(pg_redis_env):
    sessions = pg_redis_env["sessions"]
    engine = pg_redis_env["engine"]
    stream = pg_redis_env["stream"]
    group = pg_redis_env["group"]
    schema = pg_redis_env["schema"]
    redis = Redis.from_url(pg_redis_env["redis_url"], decode_responses=True)
    try:
        # 1. Restart recovery: message read by group but not ACKed before crash
        await redis.xgroup_create(stream, group, id="0", mkstream=True)
        await redis.xadd(
            stream,
            _envelope_fields(
                event_id="evt-pending-restart",
                payload={
                    "catalogVersion": "cat-v1",
                    "changedAt": "2026-12-29T05:00:00Z",
                    "products": [_product_item("p-restart", "CREATED", 1, price=4000, discount_price=3500)],
                },
            ),
        )
        await redis.xreadgroup(group, group, {stream: ">"}, count=1)
        assert (await redis.xpending(stream, group))["pending"] == 1

        # 2. Start actual background consumer loop via consume_catalog_events(settings)
        url = engine.url
        settings = Settings(
            _env_file=None,
            db_host=url.host or "localhost",
            db_port=url.port or 5432,
            db_name=url.database or "yorijori",
            db_schema=schema,
            db_username=url.username or "postgres",
            db_password=url.password or "postgres",
            redis_url=pg_redis_env["redis_url"],
            event_consumer_enabled=True,
            event_catalog_stream=stream,
            event_consumer_group=group,
            event_consumer_block_ms=100,
            event_claim_idle_ms=100,
            event_retry_delay_seconds=0.1,
        )
        task = asyncio.create_task(event_consumer.consume_catalog_events(settings))
        raw_redis = Redis.from_url(pg_redis_env["redis_url"], decode_responses=False)
        try:
            # Publish malformed non-UTF-8 raw bytes followed by a brand-new valid event
            await raw_redis.xadd(
                stream,
                {
                    b"eventId": b"evt-live-bad-utf8",
                    b"eventType": b"ProductChanged",
                    b"payload": b"\xff\xfe\x80",
                },
            )
            await redis.xadd(
                stream,
                _envelope_fields(
                    event_id="evt-live-bg",
                    aggregate_revision=2,
                    payload={
                        "catalogVersion": "cat-v2",
                        "changedAt": "2026-12-29T06:00:00Z",
                        "products": [_product_item("p-live", "CREATED", 1, price=7000, discount_price=6500)],
                    },
                ),
            )
            dead_stream = pg_redis_env["dead_stream"]
            deadline = asyncio.get_running_loop().time() + 10.0
            while asyncio.get_running_loop().time() < deadline:
                with sessions() as db:
                    found = find_snapshots(db, ["p-restart", "p-live"])
                if (
                    len(found) == 2
                    and (await redis.xpending(stream, group))["pending"] == 0
                    and await redis.xlen(dead_stream) == 1
                ):
                    break
                await asyncio.sleep(0.05)
            else:
                pytest.fail("Background EVT-006 consumer did not isolate bad UTF-8 and process valid events")
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            await raw_redis.aclose()

        dead_entries = await redis.xrange(pg_redis_env["dead_stream"])
        assert len(dead_entries) == 1
        assert "UTF-8" in dead_entries[0][1]["error"]
        with sessions() as db:
            found = find_snapshots(db, ["p-restart", "p-live"])
            assert found["p-restart"].price_krw == Decimal("3500.00")
            assert found["p-live"].price_krw == Decimal("6500.00")
    finally:
        await redis.aclose()
