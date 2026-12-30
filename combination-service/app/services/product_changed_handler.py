"""EVT-006 (ProductChanged) envelope/payload validation and atomic snapshot handler."""

import json
import logging
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from decimal import ROUND_HALF_UP, Decimal, InvalidOperation
from typing import Any

from sqlalchemy.orm import Session, sessionmaker

from app.services.product_snapshot_repository import (
    mark_inbox_processed,
    mark_product_snapshot_deleted,
    upsert_product_snapshot,
)

CONSUMER_NAME = "combination-service.EVT-006"
SOURCE_SERVICE = "catalog-service"
EVENT_TYPE = "ProductChanged"
CHANGE_TYPES = frozenset({"CREATED", "UPDATED", "DELETED"})

_INT64_MIN = -(2**63)
_INT64_MAX = 2**63 - 1
_MAX_PRICE = Decimal("999999999999.99")
_MAX_RATING = Decimal("99.99")
_TWO_PLACES = Decimal("0.01")

log = logging.getLogger(__name__)


class InvalidEventError(ValueError):
    """Non-retryable schema/contract error on an incoming event.

    Messages MUST NOT contain PII or raw DB row values because they are copied to
    the dead-letter stream's ``error`` field.
    """


@dataclass(frozen=True)
class EventEnvelope:
    """Validated 8-field common event envelope (common-event/README.md §2)."""

    event_id: str
    event_type: str
    aggregate_type: str
    aggregate_id: str
    aggregate_revision: int
    schema_version: str
    occurred_at: datetime
    payload: dict[str, Any]


@dataclass(frozen=True)
class ChangedProductItem:
    """Validated entry inside EVT-006 payload.products[]."""

    product_id: str
    change_type: str
    source_revision: int
    name: str | None
    brand: str | None
    department: str | None
    category_id: str | None
    category_leaf: str | None
    image_url: str | None
    product_url: str | None
    unit: str | None
    price: Decimal | None
    discount_price: Decimal | None
    sold_out: bool | None
    recommendable: bool | None
    mode_scope: str | None
    semantic_id: str | None
    allergen_labels: list[dict[str, Any]] | None
    attribute_ids: list[str] | None
    review_count: int | None
    average_rating: Decimal | None
    raw_payload: dict[str, Any]


@dataclass(frozen=True)
class ProductChangedEvent:
    """Validated EVT-006 ProductChanged payload."""

    event_id: str
    load_batch_id: str | None
    catalog_version: str
    changed_at: datetime
    products: tuple[ChangedProductItem, ...]


@dataclass(frozen=True)
class ProductChangedResult:
    """Outcome summary of applying one EVT-006 event."""

    event_id: str
    duplicate: bool
    applied: int
    skipped_stale: int


def _require_text(name: str, value: Any, max_len: int | None = None) -> str:
    if not isinstance(value, str) or not value.strip():
        raise InvalidEventError(f"{name} 없음")
    if max_len is not None and len(value) > max_len:
        raise InvalidEventError(f"{name} 길이 초과: 최대 {max_len}자")
    return value


def _optional_text(name: str, value: Any, max_len: int | None = None) -> str | None:
    if value is None:
        return None
    if not isinstance(value, str):
        raise InvalidEventError(f"{name} 형식 오류")
    if max_len is not None and len(value) > max_len:
        raise InvalidEventError(f"{name} 길이 초과: 최대 {max_len}자")
    return value


def _parse_int64_str(name: str, value: Any) -> int:
    if not isinstance(value, str) or not value.strip():
        raise InvalidEventError(f"{name} 없음")
    try:
        parsed = int(value)
    except ValueError:
        raise InvalidEventError(f"{name}이 숫자가 아님") from None
    if parsed < _INT64_MIN or parsed > _INT64_MAX:
        raise InvalidEventError(f"{name} 범위 초과")
    return parsed


def _parse_strict_non_negative_int(name: str, value: Any, *, required: bool) -> int | None:
    if value is None:
        if required:
            raise InvalidEventError(f"{name}: 0 이상 정수 필수")
        return None
    if type(value) is not int or value < 0 or value > _INT64_MAX:
        raise InvalidEventError(f"{name}: 0 이상 정수여야 함")
    return value


def _parse_optional_bool(name: str, value: Any) -> bool | None:
    if value is None:
        return None
    if type(value) is not bool:
        raise InvalidEventError(f"{name}: boolean 형식 오류")
    return value


def _parse_optional_decimal(name: str, value: Any, *, max_value: Decimal) -> Decimal | None:
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float, Decimal, str)):
        raise InvalidEventError(f"{name}: 숫자 형식 오류")
    try:
        dec = value if isinstance(value, Decimal) else Decimal(str(value))
    except InvalidOperation:
        raise InvalidEventError(f"{name}: 숫자 형식 오류") from None
    if not dec.is_finite() or dec < 0 or dec > max_value:
        raise InvalidEventError(f"{name}: 허용 범위 초과")
    return dec.quantize(_TWO_PLACES, rounding=ROUND_HALF_UP)


def _parse_offset_datetime(name: str, value: Any) -> datetime:
    if not isinstance(value, str) or not value.strip():
        raise InvalidEventError(f"{name} 없음")
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError:
        raise InvalidEventError(f"{name} 형식 오류") from None
    if parsed.utcoffset() is None:
        raise InvalidEventError(f"{name} 타임존 오프셋 필수")
    try:
        return parsed.astimezone(UTC)
    except (ValueError, OverflowError):
        raise InvalidEventError(f"{name} 형식 오류") from None


def _parse_allergen_labels(value: Any) -> list[dict[str, Any]] | None:
    if value is None:
        return None
    if not isinstance(value, list) or any(not isinstance(item, dict) for item in value):
        raise InvalidEventError("products.allergenLabels: 객체 배열이어야 함")
    return [dict(item) for item in value]


def _parse_attribute_ids(value: Any) -> list[str] | None:
    if value is None:
        return None
    if not isinstance(value, list) or any(
        not isinstance(item, str) or not item.strip() for item in value
    ):
        raise InvalidEventError("products.attributeIds: 문자열 배열이어야 함")
    return list(value)


def parse_event_envelope(fields: Mapping[str, Any]) -> EventEnvelope:
    """Validate and parse the 8-field Redis Stream event envelope."""
    event_id = _require_text("eventId", fields.get("eventId"), 64)
    event_type = _require_text("eventType", fields.get("eventType"), 100)
    aggregate_type = _require_text("aggregateType", fields.get("aggregateType"), 60)
    aggregate_id = _require_text("aggregateId", fields.get("aggregateId"), 64)
    aggregate_revision = _parse_int64_str("aggregateRevision", fields.get("aggregateRevision"))
    schema_version = _require_text("schemaVersion", fields.get("schemaVersion"), 30)
    occurred_at = _parse_offset_datetime("occurredAt", fields.get("occurredAt"))
    raw_payload = _require_text("payload", fields.get("payload"))
    try:
        parsed_payload = json.loads(raw_payload)
    except ValueError:
        raise InvalidEventError("payload가 JSON 객체가 아님") from None
    if not isinstance(parsed_payload, dict):
        raise InvalidEventError("payload가 JSON 객체가 아님")
    return EventEnvelope(
        event_id=event_id,
        event_type=event_type,
        aggregate_type=aggregate_type,
        aggregate_id=aggregate_id,
        aggregate_revision=aggregate_revision,
        schema_version=schema_version,
        occurred_at=occurred_at,
        payload=parsed_payload,
    )


def parse_product_changed_event(
    envelope: EventEnvelope,
    *,
    expected_event_type: str = EVENT_TYPE,
) -> ProductChangedEvent:
    """Validate EVT-006 ProductChanged payload fields and all product items."""
    if envelope.event_type != expected_event_type:
        raise InvalidEventError("지원하지 않는 eventType")
    payload = envelope.payload

    raw_payload_event_id = payload.get("eventId")
    if raw_payload_event_id is not None:
        if not isinstance(raw_payload_event_id, str):
            raise InvalidEventError("payload.eventId 형식 오류")
        if raw_payload_event_id.strip():
            if len(raw_payload_event_id) > 64:
                raise InvalidEventError("payload.eventId 길이 초과: 최대 64자")
            if raw_payload_event_id != envelope.event_id:
                raise InvalidEventError("payload.eventId와 봉투 eventId 불일치")

    raw_batch = _optional_text("loadBatchId", payload.get("loadBatchId"), 64)
    load_batch_id = raw_batch.strip() if raw_batch and raw_batch.strip() else None
    catalog_version = _require_text("catalogVersion", payload.get("catalogVersion"), 100)

    raw_changed_at = payload.get("changedAt")
    if raw_changed_at is None or (isinstance(raw_changed_at, str) and not raw_changed_at.strip()):
        changed_at = envelope.occurred_at
    else:
        changed_at = _parse_offset_datetime("changedAt", raw_changed_at)

    raw_products = payload.get("products")
    if not isinstance(raw_products, list) or len(raw_products) == 0:
        raise InvalidEventError("products: 1개 이상 배열 필수")

    items: list[ChangedProductItem] = []
    for raw_item in raw_products:
        if not isinstance(raw_item, dict):
            raise InvalidEventError("products: 항목이 객체가 아님")
        product_id = _require_text("products.productId", raw_item.get("productId"), 64)
        change_type = raw_item.get("changeType")
        if not isinstance(change_type, str) or change_type not in CHANGE_TYPES:
            raise InvalidEventError("products.changeType: CREATED, UPDATED, DELETED 중 하나")
        source_revision = _parse_strict_non_negative_int(
            "products.sourceRevision",
            raw_item.get("sourceRevision"),
            required=True,
        )
        assert source_revision is not None
        if change_type == "DELETED":
            name = _optional_text("products.name", raw_item.get("name"))
        else:
            name = _require_text("products.name", raw_item.get("name"))

        items.append(
            ChangedProductItem(
                product_id=product_id,
                change_type=change_type,
                source_revision=source_revision,
                name=name,
                brand=_optional_text("products.brand", raw_item.get("brand"), 255),
                department=_optional_text("products.department", raw_item.get("department"), 100),
                category_id=_optional_text("products.categoryId", raw_item.get("categoryId"), 64),
                category_leaf=_optional_text(
                    "products.categoryLeaf", raw_item.get("categoryLeaf"), 100
                ),
                image_url=_optional_text("products.imageUrl", raw_item.get("imageUrl")),
                product_url=_optional_text("products.productUrl", raw_item.get("productUrl")),
                unit=_optional_text("products.unit", raw_item.get("unit")),
                price=_parse_optional_decimal(
                    "products.price", raw_item.get("price"), max_value=_MAX_PRICE
                ),
                discount_price=_parse_optional_decimal(
                    "products.discountPrice", raw_item.get("discountPrice"), max_value=_MAX_PRICE
                ),
                sold_out=_parse_optional_bool("products.soldOut", raw_item.get("soldOut")),
                recommendable=_parse_optional_bool(
                    "products.recommendable", raw_item.get("recommendable")
                ),
                mode_scope=_optional_text("products.modeScope", raw_item.get("modeScope"), 20),
                semantic_id=_optional_text("products.semanticId", raw_item.get("semanticId"), 30),
                allergen_labels=_parse_allergen_labels(raw_item.get("allergenLabels")),
                attribute_ids=_parse_attribute_ids(raw_item.get("attributeIds")),
                review_count=_parse_strict_non_negative_int(
                    "products.reviewCount", raw_item.get("reviewCount"), required=False
                ),
                average_rating=_parse_optional_decimal(
                    "products.averageRating", raw_item.get("averageRating"), max_value=_MAX_RATING
                ),
                raw_payload=dict(raw_item),
            )
        )

    return ProductChangedEvent(
        event_id=envelope.event_id,
        load_batch_id=load_batch_id,
        catalog_version=catalog_version,
        changed_at=changed_at,
        products=tuple(items),
    )


class ProductChangedHandler:
    """Applies one EVT-006 event atomically with inbox deduplication."""

    def __init__(
        self,
        session_local: sessionmaker[Session],
        *,
        consumer_name: str = CONSUMER_NAME,
        expected_event_type: str = EVENT_TYPE,
        clock: Callable[[], datetime] | None = None,
    ):
        self._session_local = session_local
        self._consumer_name = consumer_name
        self._expected_event_type = expected_event_type
        self._clock = clock or (lambda: datetime.now(UTC))

    @property
    def expected_event_type(self) -> str:
        return self._expected_event_type

    def handle_fields(self, fields: Mapping[str, Any]) -> ProductChangedResult:
        envelope = parse_event_envelope(fields)
        return self.handle_envelope(envelope)

    def handle_envelope(self, envelope: EventEnvelope) -> ProductChangedResult:
        event = parse_product_changed_event(
            envelope, expected_event_type=self._expected_event_type
        )
        now_utc = self._clock()
        with self._session_local() as db:
            try:
                is_new = mark_inbox_processed(
                    db,
                    consumer_name=self._consumer_name,
                    event_id=envelope.event_id,
                    source_service=SOURCE_SERVICE,
                    aggregate_id=envelope.aggregate_id,
                    aggregate_revision=envelope.aggregate_revision,
                    processed_at=now_utc,
                )
                if not is_new:
                    db.commit()
                    log.info(
                        "EVT-006 duplicate skipped: consumer=%s eventId=%s",
                        self._consumer_name,
                        envelope.event_id,
                    )
                    return ProductChangedResult(
                        event_id=envelope.event_id,
                        duplicate=True,
                        applied=0,
                        skipped_stale=0,
                    )

                applied = 0
                skipped_stale = 0
                for item in event.products:
                    if item.change_type == "DELETED":
                        updated = mark_product_snapshot_deleted(
                            db,
                            product_id=item.product_id,
                            name=item.name,
                            load_batch_id=event.load_batch_id,
                            catalog_version=event.catalog_version,
                            source_revision=item.source_revision,
                            source_payload=item.raw_payload,
                            changed_at=event.changed_at,
                            now_utc=now_utc,
                        )
                    else:
                        assert item.name is not None
                        sale_price = (
                            item.discount_price
                            if item.discount_price is not None
                            else item.price
                        )
                        updated = upsert_product_snapshot(
                            db,
                            product_id=item.product_id,
                            name=item.name,
                            brand=item.brand,
                            department=item.department,
                            category_id=item.category_id,
                            category_leaf=item.category_leaf,
                            image_url=item.image_url,
                            product_url=item.product_url,
                            unit=item.unit,
                            price_krw=sale_price,
                            list_price_krw=item.price,
                            is_sold_out=item.sold_out,
                            recommendable=item.recommendable,
                            mode_scope=item.mode_scope,
                            semantic_id=item.semantic_id,
                            allergen_labels=item.allergen_labels,
                            attribute_ids=item.attribute_ids,
                            source_review_count=item.review_count,
                            source_average_rating=item.average_rating,
                            load_batch_id=event.load_batch_id,
                            catalog_version=event.catalog_version,
                            source_revision=item.source_revision,
                            source_payload=item.raw_payload,
                            changed_at=event.changed_at,
                            now_utc=now_utc,
                        )
                    if updated:
                        applied += 1
                    else:
                        skipped_stale += 1

                db.commit()
            except BaseException:
                db.rollback()
                raise

        log.info(
            "EVT-006 applied: eventId=%s catalogVersion=%s total=%d applied=%d stale=%d",
            event.event_id,
            event.catalog_version,
            len(event.products),
            applied,
            skipped_stale,
        )
        return ProductChangedResult(
            event_id=event.event_id,
            duplicate=False,
            applied=applied,
            skipped_stale=skipped_stale,
        )
