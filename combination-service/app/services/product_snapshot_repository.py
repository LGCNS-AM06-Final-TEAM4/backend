"""Persistence layer for EVT-006 inbox deduplication and product snapshots."""

from collections.abc import Sequence
from datetime import datetime
from decimal import Decimal
from typing import Any

from sqlalchemy import select, text
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.orm import Session

from app.models.product_snapshot import InboxEvent, ProductSnapshot

DELETED_PRODUCT_FALLBACK_NAME = "(삭제된 상품)"


def _dialect_name(db: Session) -> str:
    bind = db.get_bind()
    return bind.dialect.name if bind is not None else "postgresql"


def _dialect_insert(db: Session, model: type[InboxEvent] | type[ProductSnapshot]):
    if _dialect_name(db) == "sqlite":
        return sqlite_insert(model)
    return pg_insert(model)


def lock_inbox_aggregate(db: Session, *, consumer_name: str, aggregate_id: str) -> None:
    """Serialize same-(consumer, aggregate) event processing on PostgreSQL."""
    if _dialect_name(db) != "postgresql":
        return
    db.execute(
        text(
            "SELECT pg_advisory_xact_lock("
            "hashtextextended('inbox:' || :consumer_name || ':' || :aggregate_id, 0)"
            ")"
        ),
        {"consumer_name": consumer_name, "aggregate_id": aggregate_id},
    )


def mark_inbox_processed(
    db: Session,
    *,
    consumer_name: str,
    event_id: str,
    source_service: str,
    aggregate_id: str,
    aggregate_revision: int,
    processed_at: datetime,
) -> bool:
    """Record processed event inside the caller's transaction. Returns False on duplicate."""
    lock_inbox_aggregate(db, consumer_name=consumer_name, aggregate_id=aggregate_id)
    stmt = (
        _dialect_insert(db, InboxEvent)
        .values(
            consumer_name=consumer_name,
            event_id=event_id,
            source_service=source_service,
            aggregate_id=aggregate_id,
            aggregate_revision=aggregate_revision,
            processed_at=processed_at,
        )
        .on_conflict_do_nothing(index_elements=["consumer_name", "event_id"])
        .returning(InboxEvent.event_id)
    )
    return db.execute(stmt).scalar_one_or_none() is not None


def upsert_product_snapshot(
    db: Session,
    *,
    product_id: str,
    name: str,
    brand: str | None,
    department: str | None,
    category_id: str | None,
    category_leaf: str | None,
    image_url: str | None,
    product_url: str | None,
    unit: str | None,
    price_krw: Decimal | None,
    list_price_krw: Decimal | None,
    is_sold_out: bool | None,
    recommendable: bool | None,
    mode_scope: str | None,
    semantic_id: str | None,
    allergen_labels: list[dict[str, Any]] | None,
    attribute_ids: list[str] | None,
    source_review_count: int | None,
    source_average_rating: Decimal | None,
    load_batch_id: str | None,
    catalog_version: str,
    source_revision: int,
    source_payload: dict[str, Any],
    changed_at: datetime,
    now_utc: datetime,
) -> bool:
    """Insert or update snapshot only when incoming source_revision is strictly greater."""
    insert_stmt = _dialect_insert(db, ProductSnapshot).values(
        product_id=product_id,
        name=name,
        brand=brand,
        department=department,
        category_id=category_id,
        category_leaf=category_leaf,
        image_url=image_url,
        product_url=product_url,
        unit=unit,
        price_krw=price_krw,
        list_price_krw=list_price_krw,
        is_sold_out=is_sold_out,
        recommendable=recommendable,
        mode_scope=mode_scope,
        semantic_id=semantic_id,
        allergen_labels=allergen_labels,
        attribute_ids=attribute_ids,
        source_review_count=source_review_count,
        source_average_rating=source_average_rating,
        load_batch_id=load_batch_id,
        catalog_version=catalog_version,
        source_revision=source_revision,
        source_payload=source_payload,
        changed_at=changed_at,
        deleted_at=None,
        received_at=now_utc,
        updated_at=now_utc,
    )
    excluded = insert_stmt.excluded
    stmt = insert_stmt.on_conflict_do_update(
        index_elements=["product_id"],
        set_={
            "name": excluded.name,
            "brand": excluded.brand,
            "department": excluded.department,
            "category_id": excluded.category_id,
            "category_leaf": excluded.category_leaf,
            "image_url": excluded.image_url,
            "product_url": excluded.product_url,
            "unit": excluded.unit,
            "price_krw": excluded.price_krw,
            "list_price_krw": excluded.list_price_krw,
            "is_sold_out": excluded.is_sold_out,
            "recommendable": excluded.recommendable,
            "mode_scope": excluded.mode_scope,
            "semantic_id": excluded.semantic_id,
            "allergen_labels": excluded.allergen_labels,
            "attribute_ids": excluded.attribute_ids,
            "source_review_count": excluded.source_review_count,
            "source_average_rating": excluded.source_average_rating,
            "load_batch_id": excluded.load_batch_id,
            "catalog_version": excluded.catalog_version,
            "source_revision": excluded.source_revision,
            "source_payload": excluded.source_payload,
            "changed_at": excluded.changed_at,
            "deleted_at": None,
            "received_at": excluded.received_at,
            "updated_at": excluded.updated_at,
        },
        where=ProductSnapshot.source_revision < excluded.source_revision,
    ).returning(ProductSnapshot.product_id)
    return db.execute(stmt).scalar_one_or_none() is not None


def mark_product_snapshot_deleted(
    db: Session,
    *,
    product_id: str,
    name: str | None,
    load_batch_id: str | None,
    catalog_version: str,
    source_revision: int,
    source_payload: dict[str, Any],
    changed_at: datetime,
    now_utc: datetime,
) -> bool:
    """Record a tombstone row or mark an existing row deleted if source_revision advances."""
    tombstone_name = name.strip() if isinstance(name, str) and name.strip() else DELETED_PRODUCT_FALLBACK_NAME
    insert_stmt = _dialect_insert(db, ProductSnapshot).values(
        product_id=product_id,
        name=tombstone_name,
        is_sold_out=True,
        recommendable=False,
        load_batch_id=load_batch_id,
        catalog_version=catalog_version,
        source_revision=source_revision,
        source_payload=source_payload,
        changed_at=changed_at,
        deleted_at=changed_at,
        received_at=now_utc,
        updated_at=now_utc,
    )
    excluded = insert_stmt.excluded
    stmt = insert_stmt.on_conflict_do_update(
        index_elements=["product_id"],
        set_={
            "is_sold_out": True,
            "recommendable": False,
            "load_batch_id": excluded.load_batch_id,
            "catalog_version": excluded.catalog_version,
            "source_revision": excluded.source_revision,
            "source_payload": excluded.source_payload,
            "changed_at": excluded.changed_at,
            "deleted_at": excluded.deleted_at,
            "received_at": excluded.received_at,
            "updated_at": excluded.updated_at,
        },
        where=ProductSnapshot.source_revision < excluded.source_revision,
    ).returning(ProductSnapshot.product_id)
    return db.execute(stmt).scalar_one_or_none() is not None


def find_snapshot(
    db: Session,
    product_id: str,
    *,
    include_deleted: bool = False,
) -> ProductSnapshot | None:
    """Lookup a single product snapshot by product_id."""
    stmt = select(ProductSnapshot).where(ProductSnapshot.product_id == product_id)
    if not include_deleted:
        stmt = stmt.where(ProductSnapshot.deleted_at.is_(None))
    return db.scalars(stmt).first()


def find_snapshots(
    db: Session,
    product_ids: Sequence[str],
    *,
    include_deleted: bool = False,
) -> dict[str, ProductSnapshot]:
    """Lookup multiple product snapshots keyed by product_id."""
    unique_ids = list(dict.fromkeys(product_ids))
    if not unique_ids:
        return {}
    stmt = select(ProductSnapshot).where(ProductSnapshot.product_id.in_(unique_ids))
    if not include_deleted:
        stmt = stmt.where(ProductSnapshot.deleted_at.is_(None))
    rows = db.scalars(stmt).all()
    return {row.product_id: row for row in rows}
