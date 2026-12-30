"""Unit, SQLite, and real PostgreSQL 18.7 + Valkey 8.1 integration tests for EVT-001 (WBS 3.4.4)."""

from __future__ import annotations

import asyncio
import json
import os
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from pathlib import Path
from threading import Barrier
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from redis.asyncio import Redis
from redis.exceptions import RedisError
from sqlalchemy import create_engine, event, select, text
from sqlalchemy.exc import DBAPIError, IntegrityError, OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app
from app.models.combination import (
    Combination,
    CombinationGenerationCommand,
    CombinationOutbox,
    CombinationSaveCommand,
)
from app.models.generation_job import CalculatedCombination, GenerationJob
from app.models.inbox_event import InboxEvent
from app.models.shopping import AiCallLog, Command, CommandClaim, Shopping
from app.models.withdrawn_user import WithdrawnUser
from app.services.card_images import CardImage, ImageClaim, ImageUsage
from app.services.card_jobs import Snapshot
from app.services.combination_editor import (
    CombinationError,
    save_combination,
    save_edit,
    store_completed_combination,
)
from app.services.event_publisher import publish_outbox_batch
from app.services.event_runtime import CardRun, EventRuntime
from app.services.job_repository import JobRepository
from app.services.job_worker import draft_payload
from app.services.user_withdrawn_handler import (
    CONSUMER_NAME,
    ERR_DATA_INTEGRITY,
    ERR_WITHDRAWAL_FAILED,
    EVENT_TYPE,
    RESULT_AGGREGATE_TYPE,
    RESULT_DONE_REVISION,
    RESULT_EVENT_TYPE,
    RESULT_FAILED_REVISION,
    RESULT_SCHEMA_VERSION,
    RESULT_SERVICE_NAME,
    RESULT_STATUS_DONE,
    RESULT_STATUS_FAILED,
    SOURCE_SERVICE,
    InvalidEventError,
    UserWithdrawnHandler,
    parse_event_envelope,
    parse_user_withdrawn_payload,
)
from app.services.withdrawal_consumer import (
    UserWithdrawnStreamConsumer,
    _is_outage,
    _is_permanent,
)

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def make_evt001_fields(
    *,
    event_id: str | None = None,
    request_id: str | None = None,
    user_id: str = "user-withdrawn-1",
    lifecycle_key: str | None = None,
    aggregate_id: str | None = None,
    aggregate_revision: str = "2",
    schema_version: str = "1",
    event_type: str = EVENT_TYPE,
    occurred_at: str = "2026-12-29T05:30:00.123456Z",
    withdrawn_at: str = "2026-12-29T05:30:00.123456Z",
    payload_override: str | None = None,
) -> dict[str, str]:
    resolved_event_id = event_id or str(uuid4())
    resolved_request_id = request_id or str(uuid4())
    resolved_lifecycle = user_id if lifecycle_key is None else lifecycle_key
    resolved_agg_id = user_id if aggregate_id is None else aggregate_id
    payload = (
        payload_override
        if payload_override is not None
        else json.dumps(
            {
                "requestId": resolved_request_id,
                "userId": user_id,
                "withdrawnAt": withdrawn_at,
                "lifecycleKey": resolved_lifecycle,
            },
            ensure_ascii=False,
        )
    )
    return {
        "eventId": resolved_event_id,
        "eventType": event_type,
        "aggregateType": "User",
        "aggregateId": resolved_agg_id,
        "aggregateRevision": aggregate_revision,
        "schemaVersion": schema_version,
        "occurredAt": occurred_at,
        "payload": payload,
    }


def seed_user_universe(
    db: Session,
    user_id: str,
    prefix: str,
    *,
    include_published_outbox: bool = False,
) -> dict[str, str]:
    """Populate every user-owned table in combination-service for one user."""
    now = datetime(2026, 12, 29, 5, 0, 0, tzinfo=UTC)
    req_id = f"{prefix}-req"
    card_run_id = f"{prefix}-card-run"
    job_id = f"{prefix}-job"
    combo_id = f"{prefix}-combo"
    unpub_event_id = f"{prefix}-evt-unpub"
    pub_event_id = f"{prefix}-evt-pub"
    cmd_key = f"{prefix}-cmd-key"
    claim_key = f"{prefix}-claim-key"
    save_key = f"{prefix}-save-key"

    db.add(
        Shopping(
            id=req_id,
            owner=user_id,
            payload={"status": "CONFIRMED", "conditions": {"situation": "집들이"}},
            revision=2,
            dirty_count=False,
            expires=1_900_000_000.0,
        )
    )
    db.flush()
    db.add(
        Command(
            owner=user_id,
            key=cmd_key,
            request_id=req_id,
            body={"confirm": True},
            response={"requestId": req_id},
        )
    )
    db.add(
        CommandClaim(
            owner=user_id,
            key=claim_key,
            request_id=req_id,
            body={"confirm": True},
            fingerprint={"hash": "abc"},
        )
    )
    db.add(
        CardRun(
            id=card_run_id,
            request_id=req_id,
            owner=user_id,
            snapshot={"owner": user_id, "requestId": req_id},
            status="SUCCEEDED",
            deadline=1_900_000_000.0,
            cards=[{"eventCardId": f"{prefix}-card-1"}],
        )
    )
    db.add(
        GenerationJob(
            id=job_id,
            owner_id=user_id,
            kind="COMBINATION",
            command_key=f"{prefix}-gen-cmd",
            body={"requestId": req_id, "eventCardId": f"{prefix}-card-1"},
            request_id=req_id,
            event_card_id=f"{prefix}-card-1",
            condition_revision=1,
            snapshot={"conditionRevision": 1},
            status="SUCCEEDED",
            stage="SETTING_CARDS",
            result_id=combo_id,
            attempts=1,
            created_at=1_800_000_000.0,
        )
    )
    db.flush()
    db.add(
        CalculatedCombination(
            id=combo_id,
            job_id=job_id,
            owner_id=user_id,
            version=1,
            calculation={"items": [{"productId": "p1", "quantity": 1, "unitPrice": 1000}]},
            created_at=1_800_000_001.0,
        )
    )
    db.add(
        Combination(
            id=combo_id,
            owner=user_id,
            version=1,
            calculation={"items": [{"productId": "p1", "quantity": 1, "unitPrice": 1000}]},
            context={"combinationId": combo_id, "saved": True, "title": f"{prefix} 조합"},
            product_reviews=[{"productId": "p1", "warnings": []}],
            last_save_occurred_at=now,
        )
    )
    db.add(
        CombinationSaveCommand(
            owner=user_id,
            key=save_key,
            request_hash="0" * 64,
            combination_id=combo_id,
            event_id=unpub_event_id,
            response={"combinationId": combo_id, "saved": True},
        )
    )
    db.add(
        CombinationGenerationCommand(
            id=combo_id,
            payload={"owner": user_id, "context": {"combinationId": combo_id}},
        )
    )
    db.add(
        CombinationOutbox(
            event_id=unpub_event_id,
            event_type="CombinationSaveRequested",
            aggregate_type="Combination",
            aggregate_id=combo_id,
            aggregate_revision=1,
            schema_version="1",
            payload={"eventId": unpub_event_id, "userId": user_id, "combinationId": combo_id},
            occurred_at=now,
            published_at=None,
            attempt_count=0,
        )
    )
    if include_published_outbox:
        db.add(
            CombinationOutbox(
                event_id=pub_event_id,
                event_type="CombinationSaveRequested",
                aggregate_type="Combination",
                aggregate_id=combo_id,
                aggregate_revision=1,
                schema_version="1",
                payload={"eventId": pub_event_id, "userId": user_id, "combinationId": combo_id},
                occurred_at=now,
                published_at=now,
                attempt_count=1,
            )
        )
    return {
        "req_id": req_id,
        "card_run_id": card_run_id,
        "job_id": job_id,
        "combo_id": combo_id,
        "unpub_event_id": unpub_event_id,
        "pub_event_id": pub_event_id,
    }


def seed_shared_tables(db: Session, *, call_log_request_id: str) -> None:
    """Populate system/shared tables that must remain untouched by user withdrawal."""
    db.add(
        AiCallLog(
            request_id=call_log_request_id,
            model="gpt-5.4-mini",
            input_tokens=100,
            output_tokens=50,
            latency_ms=320,
            cost_usd=0.001,
            status="SUCCEEDED",
        )
    )
    db.add(
        CardImage(
            id="shared-img-1",
            recipe_id="rcp-1",
            scene="HOME_DINING",
            theme="DEFAULT",
            s3_key="images/combination/dev/shared-img-1.jpg",
            status="APPROVED",
            provider="cloudflare",
            prompt="test prompt",
            created_at=1_800_000_000.0,
        )
    )
    db.add(
        ImageClaim(
            recipe_id="rcp-2",
            scene="HOME_DINING",
            theme="DEFAULT",
            owner=str(uuid4()),
            expires_at=1_900_000_000.0,
        )
    )
    db.add(ImageUsage(server="cloudflare", day="2026-12-29", used=3))


def count_user_rows(db: Session, user_id: str, ids: dict[str, str]) -> dict[str, int]:
    return {
        "ai_shopping_request": db.query(Shopping).filter(Shopping.owner == user_id).count(),
        "ai_shopping_command": db.query(Command).filter(Command.owner == user_id).count(),
        "ai_shopping_command_claim": db.query(CommandClaim)
        .filter(CommandClaim.owner == user_id)
        .count(),
        "ai_event_card_run": db.query(CardRun).filter(CardRun.owner == user_id).count(),
        "ai_generation_job": db.query(GenerationJob)
        .filter(GenerationJob.owner_id == user_id)
        .count(),
        "calculated_combination": db.query(CalculatedCombination)
        .filter(CalculatedCombination.owner_id == user_id)
        .count(),
        "combination_detail": db.query(Combination).filter(Combination.owner == user_id).count(),
        "combination_save_command": db.query(CombinationSaveCommand)
        .filter(CombinationSaveCommand.owner == user_id)
        .count(),
        "combination_generation_command": db.query(CombinationGenerationCommand)
        .filter(CombinationGenerationCommand.id == ids["combo_id"])
        .count(),
        "outbox_unpublished": db.query(CombinationOutbox)
        .filter(
            CombinationOutbox.event_id == ids["unpub_event_id"],
            CombinationOutbox.published_at.is_(None),
        )
        .count(),
    }


@pytest.fixture
def sqlite_sessions(tmp_path: Path):
    eng = create_engine(f"sqlite:///{tmp_path / 'evt001.sqlite'}")
    Base.metadata.create_all(eng)
    sessions = sessionmaker(autocommit=False, autoflush=False, bind=eng)
    try:
        yield eng, sessions
    finally:
        eng.dispose()


# ---------------------------------------------------------------------------
# 1. Envelope & Payload Contract Validation
# ---------------------------------------------------------------------------


def test_parse_valid_envelope_and_payload_with_utc_and_offset() -> None:
    fields = make_evt001_fields(
        event_id="evt-1",
        request_id="req-1",
        user_id="usr-42",
        occurred_at="2026-12-29T14:30:00+09:00",
        withdrawn_at="2026-12-29T05:30:00.123456Z",
    )
    envelope = parse_event_envelope(fields)
    payload = parse_user_withdrawn_payload(envelope)

    assert envelope.event_id == "evt-1"
    assert envelope.event_type == EVENT_TYPE
    assert envelope.aggregate_id == "usr-42"
    assert envelope.aggregate_revision == 2
    assert envelope.occurred_at == datetime(2026, 12, 29, 5, 30, 0, tzinfo=UTC)
    assert payload.request_id == "req-1"
    assert payload.user_id == "usr-42"
    assert payload.lifecycle_key == "usr-42"
    assert payload.withdrawn_at == datetime(2026, 12, 29, 5, 30, 0, 123456, tzinfo=UTC)


@pytest.mark.parametrize(
    "mutator",
    [
        lambda f: f.pop("eventId"),
        lambda f: f.update({"eventType": "OrderPaid"}),
        lambda f: f.update({"aggregateRevision": "not-an-int"}),
        lambda f: f.update({"aggregateRevision": "-1"}),
        lambda f: f.update({"occurredAt": "2026-12-29T05:30:00"}),  # missing tz
        lambda f: f.update({"schemaVersion": "2"}),
        lambda f: f.update({"payload": "{bad-json"}),
        lambda f: f.update({"payload": '["array"]'}),
        lambda f: f.update({"payload": '{"userId":"a","userId":"b"}'}),
        lambda f: f.update({"aggregateId": "other-user"}),  # aggregateId != userId
        lambda f: f.update(
            {
                "payload": json.dumps(
                    {
                        "requestId": "req-1",
                        "userId": "user-withdrawn-1",
                        "withdrawnAt": "2026-12-29T05:30:00Z",
                        "lifecycleKey": "different-key",
                    }
                )
            }
        ),
        lambda f: f.update(
            {
                "payload": json.dumps(
                    {
                        "requestId": "req-1",
                        "userId": "user,with,comma",
                        "withdrawnAt": "2026-12-29T05:30:00Z",
                        "lifecycleKey": "user,with,comma",
                    }
                ),
                "aggregateId": "user,with,comma",
            }
        ),
        lambda f: f.update(
            {
                "payload": json.dumps(
                    {
                        "requestId": "req-1",
                        "userId": "user-withdrawn-1",
                        "withdrawnAt": "not-a-timestamp",
                        "lifecycleKey": "user-withdrawn-1",
                    }
                )
            }
        ),
    ],
)
def test_invalid_envelope_or_payload_raises_pii_safe_error(mutator) -> None:
    fields = make_evt001_fields(user_id="user-withdrawn-1")
    mutator(fields)
    with pytest.raises(InvalidEventError) as exc_info:
        envelope = parse_event_envelope(fields)
        parse_user_withdrawn_payload(envelope)
    assert "user-withdrawn-1" not in str(exc_info.value)
    assert "user,with,comma" not in str(exc_info.value)


# ---------------------------------------------------------------------------
# 2. Atomic Deletion, Other-User Preservation, Idempotency, Empty User, Rollback
# ---------------------------------------------------------------------------


def test_handler_deletes_all_withdrawn_user_data_preserves_others_and_emits_evt007(
    sqlite_sessions,
) -> None:
    _, sessions = sqlite_sessions
    with sessions() as db:
        withdrawn_ids = seed_user_universe(
            db, "user-withdrawn", "w1", include_published_outbox=True
        )
        active_ids = seed_user_universe(db, "user-active", "a1", include_published_outbox=True)
        seed_shared_tables(db, call_log_request_id=withdrawn_ids["req_id"])
        # Another user's pending EVT-007 outbox row must never be deleted.
        db.add(
            CombinationOutbox(
                event_id="other-evt007",
                event_type=RESULT_EVENT_TYPE,
                aggregate_type=RESULT_AGGREGATE_TYPE,
                aggregate_id="other-req-id",
                aggregate_revision=RESULT_DONE_REVISION,
                schema_version=RESULT_SCHEMA_VERSION,
                payload={
                    "requestId": "other-req-id",
                    "serviceName": RESULT_SERVICE_NAME,
                    "status": RESULT_STATUS_DONE,
                    "errorCode": None,
                    "processedAt": "2026-12-29T04:00:00Z",
                },
                occurred_at=datetime(2026, 12, 29, 4, 0, 0, tzinfo=UTC),
                published_at=None,
                attempt_count=0,
            )
        )
        db.commit()

    fixed_now = datetime(2026, 12, 29, 6, 0, 5, 987654, tzinfo=UTC)
    handler = UserWithdrawnHandler(sessions, clock=lambda: fixed_now)
    fields = make_evt001_fields(
        event_id="evt-001-a",
        request_id="req-withdraw-a",
        user_id="user-withdrawn",
    )
    result = handler.handle_envelope(parse_event_envelope(fields))

    assert result.duplicate is False
    assert result.event_id == "evt-001-a"
    assert result.request_id == "req-withdraw-a"
    assert result.user_id == "user-withdrawn"
    assert result.result_event_id is not None
    assert all(result.deleted_counts[table] == 1 for table in result.deleted_counts)
    assert len(result.deleted_counts) == 10

    with sessions() as db:
        # Withdrawn user: 0 rows across all 10 user-owned tables.
        assert all(v == 0 for v in count_user_rows(db, "user-withdrawn", withdrawn_ids).values())
        # Active user: 100% preserved across all 10 tables.
        assert all(v == 1 for v in count_user_rows(db, "user-active", active_ids).values())
        # Already-published outbox row preserved for replay per common-event §4.
        assert db.get(CombinationOutbox, withdrawn_ids["pub_event_id"]) is not None
        # Shared/operational tables & other EVT-007 outbox preserved.
        assert db.get(AiCallLog, withdrawn_ids["req_id"]) is not None
        assert db.get(CardImage, "shared-img-1") is not None
        assert db.query(ImageClaim).count() == 1
        assert db.get(ImageUsage, ("cloudflare", "2026-12-29")) is not None
        assert db.get(CombinationOutbox, "other-evt007") is not None

        # Inbox receipt recorded atomically.
        inbox = db.get(InboxEvent, (CONSUMER_NAME, "evt-001-a"))
        assert inbox is not None
        assert inbox.source_service == SOURCE_SERVICE
        assert inbox.aggregate_id == "user-withdrawn"
        assert inbox.aggregate_revision == 2

        # EVT-007 WithdrawalProcessed outbox row recorded atomically with exact contract.
        evt007 = db.get(CombinationOutbox, result.result_event_id)
        assert evt007 is not None
        assert evt007.event_type == RESULT_EVENT_TYPE
        assert evt007.aggregate_type == RESULT_AGGREGATE_TYPE
        assert evt007.aggregate_id == "req-withdraw-a"
        assert evt007.aggregate_revision == RESULT_DONE_REVISION
        assert evt007.schema_version == RESULT_SCHEMA_VERSION
        assert evt007.published_at is None
        assert evt007.attempt_count == 0
        assert evt007.payload == {
            "requestId": "req-withdraw-a",
            "serviceName": RESULT_SERVICE_NAME,
            "status": RESULT_STATUS_DONE,
            "errorCode": None,
            "processedAt": "2026-12-29T06:00:05Z",
        }


def test_duplicate_event_id_is_idempotent_noop(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    with sessions() as db:
        seed_user_universe(db, "user-dup", "d1")
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    envelope = parse_event_envelope(
        make_evt001_fields(event_id="evt-dup-1", request_id="req-dup-1", user_id="user-dup")
    )
    first = handler.handle_envelope(envelope)
    assert first.duplicate is False
    assert first.result_event_id is not None

    # Insert a sentinel row after first processing to prove duplicate delivery is a strict no-op.
    with sessions() as db:
        db.add(
            Shopping(
                id="sentinel-req",
                owner="user-dup",
                payload={},
                revision=1,
                dirty_count=False,
                expires=1_900_000_000.0,
            )
        )
        db.commit()

    second = handler.handle_envelope(envelope)
    assert second.duplicate is True
    assert second.deleted_counts == {}
    assert second.result_event_id is None

    with sessions() as db:
        assert db.get(Shopping, "sentinel-req") is not None
        evt007_rows = db.scalars(
            select(CombinationOutbox).where(CombinationOutbox.event_type == RESULT_EVENT_TYPE)
        ).all()
        assert len(evt007_rows) == 1


def test_empty_user_with_zero_rows_succeeds_idempotently(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    envelope = parse_event_envelope(
        make_evt001_fields(event_id="evt-empty-1", request_id="req-empty-1", user_id="user-empty")
    )
    first = handler.handle_envelope(envelope)
    assert first.duplicate is False
    assert all(count == 0 for count in first.deleted_counts.values())
    assert first.result_event_id is not None

    second = handler.handle_envelope(envelope)
    assert second.duplicate is True
    assert second.result_event_id is None


def test_mid_transaction_error_keeps_block_emits_failed_evt007_and_retry_completes(
    sqlite_sessions,
) -> None:
    _, sessions = sqlite_sessions
    with sessions() as db:
        ids = seed_user_universe(db, "user-rollback", "rb1")
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    envelope = parse_event_envelope(
        make_evt001_fields(
            event_id="evt-rb-1",
            request_id="req-rb-1",
            user_id="user-rollback",
        )
    )

    def fail_done_outbox_only(_mapper, _connection, target: CombinationOutbox) -> None:
        if target.aggregate_revision == RESULT_DONE_REVISION:
            raise RuntimeError("simulated mid-transaction failure")

    event.listen(CombinationOutbox, "before_insert", fail_done_outbox_only)
    try:
        failed_result = handler.handle_envelope(envelope)
    finally:
        event.remove(CombinationOutbox, "before_insert", fail_done_outbox_only)

    # Tx-2 rolled back completely: inbox NOT written, all 10 user tables intact;
    # Tx-1 tombstone stays active (status=FAILED) + EVT-007(FAILED, revision=1) enqueued.
    assert failed_result.duplicate is False
    assert failed_result.status == RESULT_STATUS_FAILED
    assert failed_result.error_code == ERR_WITHDRAWAL_FAILED
    assert failed_result.result_event_id is not None

    with sessions() as db:
        assert db.get(InboxEvent, (CONSUMER_NAME, "evt-rb-1")) is None
        assert all(v == 1 for v in count_user_rows(db, "user-rollback", ids).values())
        tombstone = db.get(WithdrawnUser, "user-rollback")
        assert tombstone is not None
        assert tombstone.status == RESULT_STATUS_FAILED
        assert tombstone.error_code == ERR_WITHDRAWAL_FAILED
        failed_outbox = db.get(CombinationOutbox, failed_result.result_event_id)
        assert failed_outbox is not None
        assert failed_outbox.aggregate_revision == RESULT_FAILED_REVISION
        assert failed_outbox.payload["status"] == RESULT_STATUS_FAILED
        assert failed_outbox.payload["errorCode"] == ERR_WITHDRAWAL_FAILED

    # Retry with the exact same eventId resumes from FAILED and completes DONE.
    retry_result = handler.handle_envelope(envelope)
    assert retry_result.duplicate is False
    assert retry_result.status == RESULT_STATUS_DONE
    assert retry_result.result_event_id is not None
    with sessions() as db:
        assert db.get(InboxEvent, (CONSUMER_NAME, "evt-rb-1")) is not None
        assert all(v == 0 for v in count_user_rows(db, "user-rollback", ids).values())
        tombstone = db.get(WithdrawnUser, "user-rollback")
        assert tombstone is not None and tombstone.status == RESULT_STATUS_DONE
        assert tombstone.error_code is None
        done_outbox = db.get(CombinationOutbox, retry_result.result_event_id)
        assert done_outbox is not None
        assert done_outbox.aggregate_revision == RESULT_DONE_REVISION
        assert done_outbox.payload["status"] == RESULT_STATUS_DONE
        assert done_outbox.payload["errorCode"] is None


def test_data_integrity_error_in_tx2_reports_data_integrity_code(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    with sessions() as db:
        seed_user_universe(db, "user-int-err", "ie1")
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    envelope = parse_event_envelope(
        make_evt001_fields(
            event_id="evt-ie-1",
            request_id="req-ie-1",
            user_id="user-int-err",
        )
    )

    def fail_done_integrity(_mapper, _connection, target: CombinationOutbox) -> None:
        if target.aggregate_revision == RESULT_DONE_REVISION:
            raise IntegrityError("INSERT", {}, SimpleNamespace(sqlstate="23514"))

    event.listen(CombinationOutbox, "before_insert", fail_done_integrity)
    try:
        res = handler.handle_envelope(envelope)
    finally:
        event.remove(CombinationOutbox, "before_insert", fail_done_integrity)

    assert res.status == RESULT_STATUS_FAILED
    assert res.error_code == ERR_DATA_INTEGRITY
    with sessions() as db:
        row = db.get(CombinationOutbox, res.result_event_id)
        assert row is not None
        assert row.aggregate_revision == RESULT_FAILED_REVISION
        assert row.payload["errorCode"] == ERR_DATA_INTEGRITY


@pytest.mark.parametrize("same_request_id", [True, False])
def test_conflicting_withdrawal_binding_is_rejected_as_invalid_event(
    sqlite_sessions, same_request_id: bool
) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    first = parse_event_envelope(
        make_evt001_fields(event_id="evt-c1", request_id="req-c1", user_id="user-c1")
    )
    assert handler.handle_envelope(first).status == RESULT_STATUS_DONE

    conflict = parse_event_envelope(
        make_evt001_fields(
            event_id="evt-c2",
            request_id="req-c1" if same_request_id else "req-c2",
            user_id="user-c2" if same_request_id else "user-c1",
        )
    )
    with pytest.raises(InvalidEventError):
        handler.handle_envelope(conflict)

    with sessions() as db:
        assert db.get(WithdrawnUser, "user-c1").status == RESULT_STATUS_DONE
        assert db.get(WithdrawnUser, "user-c2") is None
        assert db.get(InboxEvent, (CONSUMER_NAME, "evt-c2")) is None


def test_redelivery_after_done_published_requeues_same_event_id(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    envelope = parse_event_envelope(
        make_evt001_fields(event_id="evt-rq-1", request_id="req-rq-1", user_id="user-rq-1")
    )
    first = handler.handle_envelope(envelope)
    assert first.duplicate is False
    assert first.result_event_id is not None

    with sessions() as db:
        row = db.get(CombinationOutbox, first.result_event_id)
        row.published_at = datetime(2026, 12, 29, 6, 1, 0, tzinfo=UTC)
        row.attempt_count = 1
        db.commit()

    second = handler.handle_envelope(envelope)
    assert second.duplicate is True
    assert second.requeued_result is True
    with sessions() as db:
        rows = db.scalars(
            select(CombinationOutbox).where(
                CombinationOutbox.event_type == RESULT_EVENT_TYPE,
                CombinationOutbox.aggregate_id == "req-rq-1",
            )
        ).all()
        assert len(rows) == 1
        assert rows[0].event_id == first.result_event_id
        assert rows[0].published_at is None
        assert rows[0].attempt_count == 0


# ---------------------------------------------------------------------------
# 2B. Race Condition Guards (HTTP In-Flight, Worker In-Flight, Post-Withdrawal)
# ---------------------------------------------------------------------------


def test_race1_inflight_http_shopping_create_and_combination_edit_blocked_after_withdrawal(
    sqlite_sessions, monkeypatch
) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    settings = Settings(
        _env_file=None, db_password="pw", trust_gateway=True, llm_mode="mock", stt_enabled=True
    )
    app = create_app(settings)

    def db_dep():
        with sessions() as db:
            yield db

    app.dependency_overrides[get_db] = db_dep
    app.state.generation_repository = JobRepository(sessions)

    # Race 1A: POST /requests starts before withdrawal; EVT-001 finishes during slow LLM extract.
    from app.api import shopping as shopping_api

    real_extract = shopping_api.shopping_extract.extract

    async def extract_with_concurrent_withdrawal(utterance, cfg, metrics):
        result = await real_extract(utterance, cfg, metrics)
        handler.handle_envelope(
            parse_event_envelope(
                make_evt001_fields(
                    event_id="evt-r1a",
                    request_id="req-r1a",
                    user_id="user-race-1a",
                )
            )
        )
        return result

    monkeypatch.setattr(shopping_api.shopping_extract, "extract", extract_with_concurrent_withdrawal)
    with TestClient(app, headers={"X-User-Id": "user-race-1a"}) as client:
        resp = client.post(
            "/api/v1/ai-shopping/requests",
            json={"inputType": "TEXT", "utterance": "집들이 4명 파스타", "cookMode": "COOK"},
        )
    assert resp.status_code == 401
    assert resp.json()["error"]["code"] == "UNAUTHORIZED"
    with sessions() as db:
        assert db.query(Shopping).filter(Shopping.owner == "user-race-1a").count() == 0

    # Race 1B: PATCH /combinations/{id} holds detached snapshot while EVT-001 completes,
    # then save_edit attempts to commit -> blocked with 401 and 0 rows resurrected.
    with sessions() as db:
        seed_user_universe(db, "user-race-1b", "r1b")
        db.commit()
        combo_row = db.get(Combination, "r1b-combo")
        db.expunge(combo_row)
    handler.handle_envelope(
        parse_event_envelope(
            make_evt001_fields(event_id="evt-r1b", request_id="req-r1b", user_id="user-race-1b")
        )
    )
    from app.schemas.combination_detail import DetailContext, ItemAssignment

    fake_ctx = DetailContext(
        combinationId="r1b-combo",
        title="변경",
        imageUrl=None,
        saved=False,
        version=1,
        draftSavedAt="2026-12-29T05:00:00Z",
        sliderLevel=0,
        sliderLevels=[],
        items=[ItemAssignment(itemId="i1", productId="p1", skuId=None, role="MAIN", excluded=False)],
        pantryLabels={},
        situationKey="HOME_PARTY",
        mode="COOK",
        servings=2,
    )
    with sessions() as db, pytest.raises(CombinationError) as exc_info:
        save_edit(db, combo_row, fake_ctx, [], combo_row.calculation)
    assert exc_info.value.status == 401
    assert exc_info.value.code == "UNAUTHORIZED"
    with sessions() as db:
        assert db.query(Combination).filter(Combination.owner == "user-race-1b").count() == 0
        assert (
            db.query(CombinationOutbox)
            .filter(CombinationOutbox.event_type == "CombinationSaveRequested")
            .count()
            == 0
        )


def test_race2_inflight_generation_worker_and_event_card_runtime_discard_after_withdrawal(
    sqlite_sessions,
) -> None:
    eng, sessions = sqlite_sessions
    repo = JobRepository(sessions, clock=lambda: 1000.0)
    handler = UserWithdrawnHandler(sessions)
    from tests.test_generation_jobs import accept_sample, provider

    # Race 2A: Combination worker claims a job before withdrawal, EVT-001 runs, then complete().
    accept_sample(repo)
    claim = repo.claim()
    assert claim is not None

    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    calc_input = parse_calculation_input(claim.snapshot["calculationInput"])
    calc_result = asyncio.run(calculate_combination(calc_input, provider()))
    payload = draft_payload(claim, calc_result)

    handler.handle_envelope(
        parse_event_envelope(
            make_evt001_fields(
                event_id="evt-r2a",
                request_id="req-r2a",
                user_id=claim.owner_id,
            )
        )
    )
    assert repo.complete(claim, calc_result, payload) is False
    assert repo.renew(claim) is False
    assert repo.fail(claim, "ERR") is False

    with sessions() as db:
        assert db.query(GenerationJob).filter(GenerationJob.owner_id == claim.owner_id).count() == 0
        assert (
            db.query(CalculatedCombination)
            .filter(CalculatedCombination.owner_id == claim.owner_id)
            .count()
            == 0
        )
        assert db.query(Combination).filter(Combination.owner == claim.owner_id).count() == 0
        assert (
            db.query(CombinationOutbox)
            .filter(CombinationOutbox.event_type == "CombinationSaveRequested")
            .count()
            == 0
        )

    # Race 2B: EventRuntime.execute runs concurrently while EVT-001 deletes the user.
    req_id = str(uuid4())
    conds = {
        "situation": "집들이",
        "headcount": 2,
        "date": None,
        "dishes": [],
        "excludes": [],
        "allergens": [],
        "cookingTime": "ANY",
        "budget": {"type": "ANY", "amountKrw": None},
    }
    snap = Snapshot("user-r2b", req_id, 1, conds, "집들이 2명", "COOK")
    runtime = EventRuntime()
    with sessions() as db:
        db.add(
            Shopping(
                id=req_id,
                owner="user-r2b",
                payload={"status": "CONFIRMED", "cookMode": "COOK", "conditions": conds},
                revision=1,
                dirty_count=False,
                expires=1_900_000_000.0,
            )
        )
        db.flush()
        card_job_id = runtime.start_cards(db, snap, str(uuid4()))
        db.get(Shopping, req_id).payload = {
            "status": "CONFIRMED",
            "cookMode": "COOK",
            "conditions": conds,
            "_cardJob": str(card_job_id),
        }
        db.commit()

    handler.handle_envelope(
        parse_event_envelope(
            make_evt001_fields(event_id="evt-r2b", request_id="req-r2b", user_id="user-r2b")
        )
    )
    runtime.execute(eng, card_job_id, snap)
    with sessions() as db:
        assert db.query(CardRun).filter(CardRun.owner == "user-r2b").count() == 0


def test_race3_post_withdrawal_http_requests_blocked_401_and_active_rejoined_users_work(
    sqlite_sessions,
) -> None:
    _, sessions = sqlite_sessions
    with sessions() as db:
        w_ids = seed_user_universe(db, "user-gone", "wg")
        a_ids = seed_user_universe(db, "user-stay", "ws")
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    handler.handle_envelope(
        parse_event_envelope(
            make_evt001_fields(event_id="evt-r3", request_id="req-r3", user_id="user-gone")
        )
    )

    settings = Settings(
        _env_file=None,
        db_password="pw",
        trust_gateway=True,
        internal_key="internal-secret",
        llm_mode="mock",
        stt_enabled=False,
    )
    app = create_app(settings)

    def db_dep():
        with sessions() as db:
            yield db

    app.dependency_overrides[get_db] = db_dep
    app.state.generation_repository = JobRepository(sessions)

    req_uuid = str(uuid4())
    job_uuid = str(uuid4())
    idem = str(uuid4())
    base_headers = {"X-User-Id": "user-gone", "Idempotency-Key": idem, "If-Match": "1"}

    with TestClient(app) as client:
        endpoints = [
            ("POST", "/api/v1/ai-shopping/requests", {"inputType": "TEXT", "utterance": "집들이 2명", "cookMode": "COOK"}),
            ("GET", f"/api/v1/ai-shopping/requests/{req_uuid}", None),
            ("PATCH", f"/api/v1/ai-shopping/requests/{req_uuid}/conditions", {"headcount": 3}),
            ("POST", f"/api/v1/ai-shopping/requests/{req_uuid}/event-cards", None),
            ("GET", f"/api/v1/ai-shopping/requests/{req_uuid}/event-cards", None),
            ("POST", "/api/v1/ai-shopping/transcriptions", None),
            ("POST", "/api/v1/combinations", {"requestId": req_uuid, "eventCardId": "card-1"}),
            ("GET", f"/api/v1/ai-shopping/jobs/{job_uuid}", None),
            ("DELETE", f"/api/v1/ai-shopping/jobs/{job_uuid}", None),
            ("GET", f"/api/v1/combinations/{w_ids['combo_id']}", None),
            ("PATCH", f"/api/v1/combinations/{w_ids['combo_id']}", {"title": "변경"}),
            ("PUT", f"/api/v1/combinations/{w_ids['combo_id']}/saved", {"saved": True}),
            ("GET", f"/api/v1/combinations/{w_ids['combo_id']}/items/i1/alternatives", None),
            ("GET", f"/api/v1/combinations/{w_ids['combo_id']}/addable-products?keyword=우유", None),
            ("PUT", f"/api/v1/combinations/{w_ids['combo_id']}/items/i1/product", {"productId": "p2"}),
            ("POST", f"/api/v1/combinations/{w_ids['combo_id']}/items", {"productId": "p2", "section": "SIDE"}),
            ("PATCH", f"/api/v1/combinations/{w_ids['combo_id']}/items/i1", {"excluded": True}),
        ]
        for method, path, body in endpoints:
            resp = client.request(method, path, json=body, headers=base_headers)
            assert resp.status_code == 401, (method, path, resp.status_code, resp.text)
            assert resp.json()["error"]["code"] == "UNAUTHORIZED", (method, path)

        # Internal snapshot GET returns 404 (not 401 internal-key error).
        snap_resp = client.get(
            f"/internal/v1/combinations/{w_ids['combo_id']}/snapshot",
            params={"userId": "user-gone"},
            headers={"X-Internal-Key": "internal-secret"},
        )
        assert snap_resp.status_code == 404
        assert snap_resp.json()["error"]["code"] == "COMBINATION_NOT_FOUND"

        # Active user and rejoined user (new userId) work without interference.
        active_resp = client.post(
            "/api/v1/ai-shopping/requests",
            json={"inputType": "TEXT", "utterance": "집들이 4명", "cookMode": "COOK"},
            headers={"X-User-Id": "user-stay"},
        )
        assert active_resp.status_code == 201
        rejoined_resp = client.post(
            "/api/v1/ai-shopping/requests",
            json={"inputType": "TEXT", "utterance": "캠핑 2명", "cookMode": "COOK"},
            headers={"X-User-Id": "user-rejoined-new-id"},
        )
        assert rejoined_resp.status_code == 201
        with sessions() as db:
            assert db.get(Combination, a_ids["combo_id"]) is not None
            assert db.query(Shopping).filter(Shopping.owner == "user-gone").count() == 0


# ---------------------------------------------------------------------------
# 3. Outbox Publisher Stream Routing (EVT-005 & EVT-007)
# ---------------------------------------------------------------------------


@pytest.mark.asyncio
async def test_outbox_publisher_routes_combination_and_withdrawal_streams(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    now = datetime(2026, 12, 29, 7, 0, 0, tzinfo=UTC)
    with sessions() as db:
        db.add(
            CombinationOutbox(
                event_id="evt-save-1",
                event_type="CombinationSaveRequested",
                aggregate_type="Combination",
                aggregate_id="combo-1",
                aggregate_revision=1,
                schema_version="1",
                payload={"eventId": "evt-save-1", "userId": "u1"},
                occurred_at=now,
                published_at=None,
                attempt_count=0,
            )
        )
        db.add(
            CombinationOutbox(
                event_id="evt-wd-res-1",
                event_type=RESULT_EVENT_TYPE,
                aggregate_type=RESULT_AGGREGATE_TYPE,
                aggregate_id="req-wd-1",
                aggregate_revision=RESULT_DONE_REVISION,
                schema_version=RESULT_SCHEMA_VERSION,
                payload={
                    "requestId": "req-wd-1",
                    "serviceName": RESULT_SERVICE_NAME,
                    "status": RESULT_STATUS_DONE,
                    "errorCode": None,
                    "processedAt": "2026-12-29T07:00:00Z",
                },
                occurred_at=now,
                published_at=None,
                attempt_count=0,
            )
        )
        db.commit()

    redis_mock = AsyncMock()
    redis_mock.xadd.return_value = "1-0"
    settings = Settings(_env_file=None, db_password="pw")

    published = await publish_outbox_batch(redis_mock, sessions, settings)
    assert set(published) == {"evt-save-1", "evt-wd-res-1"}
    routed = {
        call.args[1]["eventId"]: (call.args[0], call.args[1])
        for call in redis_mock.xadd.await_args_list
    }
    assert routed["evt-save-1"][0] == "combination-events"
    assert routed["evt-wd-res-1"][0] == "withdrawal-results"
    assert routed["evt-wd-res-1"][1]["eventType"] == RESULT_EVENT_TYPE
    assert routed["evt-wd-res-1"][1]["aggregateType"] == RESULT_AGGREGATE_TYPE
    assert routed["evt-wd-res-1"][1]["aggregateId"] == "req-wd-1"
    assert routed["evt-wd-res-1"][1]["aggregateRevision"] == "2"
    assert routed["evt-wd-res-1"][1]["schemaVersion"] == RESULT_SCHEMA_VERSION
    assert routed["evt-wd-res-1"][1]["occurredAt"] == "2026-12-29T07:00:00Z"


@pytest.mark.asyncio
async def test_outbox_publisher_skips_deleted_and_withdrawn_evt005_but_publishes_evt007(
    sqlite_sessions, monkeypatch
) -> None:
    """DFRAKE review 1: re-verify fresh DB state before XADD; skip deleted/withdrawn EVT-005, publish EVT-007."""
    from app.services import event_publisher

    _, sessions = sqlite_sessions
    now = datetime(2026, 12, 30, 1, 0, 0, tzinfo=UTC)
    with sessions() as db:
        db.add_all(
            [
                CombinationOutbox(
                    event_id="evt-save-deleted",
                    event_type="CombinationSaveRequested",
                    aggregate_type="Combination",
                    aggregate_id="combo-del",
                    aggregate_revision=1,
                    schema_version="1",
                    payload={"eventId": "evt-save-deleted", "userId": "u-del"},
                    occurred_at=now,
                    published_at=None,
                    attempt_count=0,
                ),
                CombinationOutbox(
                    event_id="evt-save-blocked",
                    event_type="CombinationSaveRequested",
                    aggregate_type="Combination",
                    aggregate_id="combo-blk",
                    aggregate_revision=1,
                    schema_version="1",
                    payload={"eventId": "evt-save-blocked", "userId": "u-blk"},
                    occurred_at=now,
                    published_at=None,
                    attempt_count=0,
                ),
                CombinationOutbox(
                    event_id="evt-wd-blk",
                    event_type=RESULT_EVENT_TYPE,
                    aggregate_type=RESULT_AGGREGATE_TYPE,
                    aggregate_id="req-blk-1",
                    aggregate_revision=RESULT_DONE_REVISION,
                    schema_version=RESULT_SCHEMA_VERSION,
                    payload={
                        "requestId": "req-blk-1",
                        "serviceName": RESULT_SERVICE_NAME,
                        "status": RESULT_STATUS_DONE,
                        "errorCode": None,
                        "processedAt": "2026-12-30T01:00:00Z",
                    },
                    occurred_at=now,
                    published_at=None,
                    attempt_count=0,
                ),
                CombinationOutbox(
                    event_id="evt-save-active",
                    event_type="CombinationSaveRequested",
                    aggregate_type="Combination",
                    aggregate_id="combo-act",
                    aggregate_revision=1,
                    schema_version="1",
                    payload={"eventId": "evt-save-active", "userId": "u-act"},
                    occurred_at=now,
                    published_at=None,
                    attempt_count=0,
                ),
            ]
        )
        db.commit()

    real_load = event_publisher.load_unpublished

    def load_then_mutate(session_local, event_types=None):
        batch = real_load(session_local, event_types)
        # Simulate EVT-001 deleting one row and blocking another user AFTER batch fetch.
        with session_local() as db:
            row = db.get(CombinationOutbox, "evt-save-deleted")
            if row is not None:
                db.delete(row)
            db.add(
                WithdrawnUser(
                    user_id="u-blk",
                    request_id="req-blk-1",
                    lifecycle_key="u-blk",
                    status="BLOCKED",
                    withdrawn_at=now,
                    created_at=now,
                    updated_at=now,
                )
            )
            db.commit()
        return batch

    monkeypatch.setattr(event_publisher, "load_unpublished", load_then_mutate)

    redis_mock = AsyncMock()

    async def xadd_and_delete_active(stream, envelope, **_kwargs):
        # Also verify mark_published does not fail if a row disappears right after XADD.
        if envelope["eventId"] == "evt-save-active":
            with sessions() as db:
                row = db.get(CombinationOutbox, "evt-save-active")
                if row is not None:
                    db.delete(row)
                    db.commit()
        return "1-0"

    redis_mock.xadd.side_effect = xadd_and_delete_active
    settings = Settings(_env_file=None, db_password="pw")

    published = await publish_outbox_batch(redis_mock, sessions, settings)
    assert set(published) == {"evt-wd-blk", "evt-save-active"}
    sent = {
        call.args[1]["eventId"]: call.args[0] for call in redis_mock.xadd.await_args_list
    }
    assert sent == {
        "evt-wd-blk": "withdrawal-results",
        "evt-save-active": "combination-events",
    }
    with sessions() as db:
        assert db.get(CombinationOutbox, "evt-wd-blk").published_at is not None
        assert db.get(CombinationOutbox, "evt-save-blocked").published_at is None


@pytest.mark.parametrize("withdrawal_status", ["BLOCKED", RESULT_STATUS_FAILED])
def test_internal_combination_snapshot_returns_404_when_withdrawn_blocked_or_failed_and_200_active(
    sqlite_sessions, completed, withdrawal_status: str
) -> None:
    """DFRAKE review 2: CMB-I01 snapshot must return 404 when owner is BLOCKED/FAILED even if row remains."""
    _, sessions = sqlite_sessions
    calculation, context, products = completed
    now = datetime(2026, 12, 30, 1, 0, 0, tzinfo=UTC)

    withdrawn_ctx = context.model_copy(update={"combinationId": "combo-withdrawn-snap"})
    active_ctx = context.model_copy(update={"combinationId": "combo-active-snap"})
    with sessions() as db:
        store_completed_combination(db, "u-withdrawn-snap", calculation, withdrawn_ctx, products)
        store_completed_combination(db, "u-active-snap", calculation, active_ctx, products)
        db.add(
            WithdrawnUser(
                user_id="u-withdrawn-snap",
                request_id=f"req-snap-{withdrawal_status}",
                lifecycle_key="u-withdrawn-snap",
                status=withdrawal_status,
                error_code=ERR_WITHDRAWAL_FAILED if withdrawal_status == RESULT_STATUS_FAILED else None,
                withdrawn_at=now,
                created_at=now,
                updated_at=now,
            )
        )
        db.commit()

    app = create_app(
        Settings(
            _env_file=None,
            db_password="pw",
            trust_gateway=True,
            internal_key="internal-secret",
            llm_mode="mock",
        )
    )

    def db_dep():
        with sessions() as db:
            yield db

    app.dependency_overrides[get_db] = db_dep

    with TestClient(app) as client:
        blocked_resp = client.get(
            "/internal/v1/combinations/combo-withdrawn-snap/snapshot",
            params={"userId": "u-withdrawn-snap"},
            headers={"X-Internal-Key": "internal-secret"},
        )
        assert blocked_resp.status_code == 404
        assert blocked_resp.json()["error"]["code"] == "COMBINATION_NOT_FOUND"

        active_resp = client.get(
            "/internal/v1/combinations/combo-active-snap/snapshot",
            params={"userId": "u-active-snap"},
            headers={"X-Internal-Key": "internal-secret"},
        )
        assert active_resp.status_code == 200
        assert active_resp.json()["data"]["combinationId"] == "combo-active-snap"


# ---------------------------------------------------------------------------
# 4. Consumer Resilience, Dead-Letter, XAUTOCLAIM, XPENDING, Lifespan, Config
# ---------------------------------------------------------------------------


def test_error_classification_helpers() -> None:
    op_err = OperationalError("stmt", {}, Exception("connection closed"))
    lock_err = DBAPIError("stmt", {}, SimpleNamespace(sqlstate="55P03"))
    uniq_err = IntegrityError("stmt", {}, SimpleNamespace(sqlstate="23505"))
    check_err = IntegrityError("stmt", {}, SimpleNamespace(sqlstate="23514"))

    assert _is_outage(op_err) is True
    assert _is_outage(lock_err) is True
    assert _is_outage(RedisError("down")) is True
    assert _is_permanent(InvalidEventError("bad")) is True
    assert _is_permanent(check_err) is True
    assert _is_permanent(uniq_err) is False


@pytest.mark.asyncio
async def test_consumer_dead_letters_schema_and_non_utf8_and_ignores_profile_changed(
    sqlite_sessions,
) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    redis = AsyncMock()
    redis.xreadgroup.return_value = [
        (
            b"identity-events",
            [
                (b"1-0", {b"eventType": b"ProfileChanged", b"eventId": b"p-1"}),
                (b"2-0", {b"eventType": b"UserWithdrawn", b"payload": b"\xff\xfe\xfd"}),
                (b"3-0", {b"eventType": b"UserWithdrawn", b"eventId": b"bad-1"}),
            ],
        )
    ]
    consumer = UserWithdrawnStreamConsumer(redis, handler)
    count = await consumer.read_new(block_ms=1)

    assert count == 3
    assert redis.xack.await_count == 3
    # Only the non-UTF-8 and malformed schema entries go to :dead; ProfileChanged is ignored.
    assert redis.xadd.await_count == 2
    dead_streams = [call.args[0] for call in redis.xadd.await_args_list]
    assert dead_streams == [
        "identity-events:combination-service:dead",
        "identity-events:combination-service:dead",
    ]
    assert redis.xadd.await_args_list[0].args[1]["originalId"] == "2-0"
    assert redis.xadd.await_args_list[1].args[1]["originalId"] == "3-0"


@pytest.mark.asyncio
async def test_consumer_unknown_event_type_held_then_dead_lettered(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    now = [100.0]
    consumer = UserWithdrawnStreamConsumer(
        AsyncMock(),
        UserWithdrawnHandler(sessions),
        unknown_hold_seconds=30.0,
        clock=lambda: now[0],
    )
    unknown_fields = {b"eventType": b"FutureEvent", b"eventId": b"f-1"}

    # Before hold expires: kept pending (no ACK, no dead-letter), returns True so next entries proceed.
    assert await consumer._process_message("10-0", unknown_fields) is True
    assert consumer.redis.xack.await_count == 0
    assert consumer.redis.xadd.await_count == 0

    now[0] = 135.0
    assert await consumer._process_message("10-0", unknown_fields) is True
    assert consumer.redis.xadd.await_count == 1
    assert consumer.redis.xack.await_count == 1


@pytest.mark.asyncio
async def test_consumer_outage_does_not_count_attempts_or_dead_letter(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    redis = AsyncMock()

    def raise_outage(_envelope):
        raise OperationalError("SELECT 1", {}, Exception("db down"))

    handler.handle_envelope = raise_outage  # type: ignore[method-assign]
    consumer = UserWithdrawnStreamConsumer(redis, handler, max_attempts=2)
    fields = make_evt001_fields()

    for _ in range(5):
        with pytest.raises(OperationalError):
            await consumer._process_message("20-0", fields)

    assert consumer._attempts == {}
    assert redis.xadd.await_count == 0
    assert redis.xack.await_count == 0


@pytest.mark.asyncio
async def test_consumer_xpending_does_not_double_count_deliveries(sqlite_sessions) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    redis = AsyncMock()
    redis.xpending_range.return_value = [{"times_delivered": 10}]

    def raise_unexpected(_envelope):
        raise RuntimeError("transient bug")

    handler.handle_envelope = raise_unexpected  # type: ignore[method-assign]
    consumer = UserWithdrawnStreamConsumer(redis, handler, max_attempts=5)
    fields = make_evt001_fields()

    # In-memory failure counting ignores Redis XPENDING times_delivered:
    # attempts 1..4 stay pending without dead-lettering, and attempt 5 dead-letters + ACKs.
    for expected in range(1, 5):
        can_continue = await consumer._process_message("30-0", fields)
        assert can_continue is False
        assert consumer._attempts["30-0"] == expected
        assert redis.xadd.await_count == 0
        assert redis.xack.await_count == 0

    can_continue = await consumer._process_message("30-0", fields)
    assert can_continue is True
    assert redis.xadd.await_count == 1
    assert redis.xack.await_count == 1
    redis.xpending_range.assert_not_awaited()


@pytest.mark.asyncio
async def test_consumer_outages_then_single_non_outage_error_recovers_done_and_evt007(
    sqlite_sessions,
) -> None:
    """Outage retries (6x) + 1 non-outage error must NOT dead-letter; recovery completes DONE+EVT-007."""
    _, sessions = sqlite_sessions
    with sessions() as db:
        ids = seed_user_universe(db, "user-outage-mix", "om1")
        db.commit()

    real_handler = UserWithdrawnHandler(sessions)
    redis = AsyncMock()
    redis.xpending_range.return_value = [{"times_delivered": 7}]

    stage = {"mode": "outage"}

    class FlakyWithdrawalHandler:
        expected_event_type = EVENT_TYPE

        def handle_envelope(self, envelope):
            if stage["mode"] == "outage":
                raise OperationalError("SELECT 1", {}, Exception("db unreachable"))
            if stage["mode"] == "non_outage":
                raise RuntimeError("transient app failure")
            return real_handler.handle_envelope(envelope)

    consumer = UserWithdrawnStreamConsumer(
        redis,
        FlakyWithdrawalHandler(),  # type: ignore[arg-type]
        max_attempts=5,
    )
    event_id = "evt-outage-mix-1"
    request_id = "req-outage-mix-1"
    fields = make_evt001_fields(
        event_id=event_id,
        request_id=request_id,
        user_id="user-outage-mix",
    )

    # 1. Six consecutive infrastructure outages (> max_attempts=5) do not increment attempts.
    for _ in range(6):
        with pytest.raises(OperationalError):
            await consumer._process_message("40-0", fields)
    assert consumer._attempts == {}
    assert redis.xadd.await_count == 0
    assert redis.xack.await_count == 0

    # 2. A single non-outage error afterwards counts as 1/5 (NOT dead-lettered despite 6 outages).
    stage["mode"] = "non_outage"
    assert await consumer._process_message("40-0", fields) is False
    assert consumer._attempts["40-0"] == 1
    assert redis.xadd.await_count == 0
    assert redis.xack.await_count == 0

    # 3. Recovery completes cleanup, marks DONE, writes EVT-007 outbox, and ACKs.
    stage["mode"] = "ok"
    assert await consumer._process_message("40-0", fields) is True
    assert redis.xadd.await_count == 0
    redis.xack.assert_awaited_once_with("identity-events", "combination-service", "40-0")
    with sessions() as db:
        assert all(v == 0 for v in count_user_rows(db, "user-outage-mix", ids).values())
        assert db.get(WithdrawnUser, "user-outage-mix").status == RESULT_STATUS_DONE
        assert db.get(InboxEvent, (CONSUMER_NAME, event_id)) is not None
        evt007 = db.scalars(
            select(CombinationOutbox).where(
                CombinationOutbox.event_type == RESULT_EVENT_TYPE,
                CombinationOutbox.aggregate_id == request_id,
            )
        ).one()
        assert evt007.payload["status"] == RESULT_STATUS_DONE

    # 4. A persistently failing non-outage event still dead-letters on max_attempts (5th failure).
    redis.reset_mock()
    stage["mode"] = "non_outage"
    bad_fields = make_evt001_fields(
        event_id="evt-persist-fail",
        request_id="req-persist-fail",
        user_id="user-persist-fail",
    )
    for expected in range(1, 5):
        assert await consumer._process_message("41-0", bad_fields) is False
        assert consumer._attempts["41-0"] == expected
        assert redis.xadd.await_count == 0
        assert redis.xack.await_count == 0
    assert await consumer._process_message("41-0", bad_fields) is True
    assert redis.xadd.await_count == 1
    redis.xack.assert_awaited_once_with("identity-events", "combination-service", "41-0")
    redis.xpending_range.assert_not_awaited()


@pytest.mark.asyncio
async def test_consumer_xautoclaim_advances_cursor_and_deduplicates_seen_ids(
    sqlite_sessions,
) -> None:
    _, sessions = sqlite_sessions
    handler = UserWithdrawnHandler(sessions)
    redis = AsyncMock()
    f1 = make_evt001_fields(event_id="e-c1", request_id="r-c1", user_id="u-c1")
    f2 = make_evt001_fields(event_id="e-c2", request_id="r-c2", user_id="u-c2")
    redis.xautoclaim.side_effect = [
        (b"100-0", [(b"100-0", f1)], [b"99-0"]),
        (b"0-0", [(b"100-0", f1), (b"101-0", f2)], []),
    ]
    consumer = UserWithdrawnStreamConsumer(redis, handler, batch_size=1)
    processed = await consumer.reclaim_idle_pending()

    assert processed == 2
    assert redis.xautoclaim.await_count == 2
    assert redis.xautoclaim.await_args_list[0].kwargs["start_id"] == "0-0"
    assert redis.xautoclaim.await_args_list[1].kwargs["start_id"] == "100-0"
    assert redis.xack.await_count == 2


def test_lifespan_skips_withdrawal_consumer_without_redis_and_starts_when_enabled(
    monkeypatch,
) -> None:
    # Default local settings (no explicit redis_url/password/host override) -> consumer NOT started.
    app_default = create_app(Settings(_env_file=None, db_password="pw"))
    with TestClient(app_default) as client:
        assert client.get("/health").status_code == 200
        assert app_default.state.withdrawal_consumer_task is None

    # Explicit enable -> consumer task starts and cancels cleanly on shutdown.
    started = asyncio.Event()
    cancelled = False

    async def fake_consumer(_settings):
        nonlocal cancelled
        started.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            cancelled = True
            raise

    monkeypatch.setattr("app.main.consume_withdrawal_events", fake_consumer)
    app_enabled = create_app(
        Settings(_env_file=None, db_password="pw", event_withdrawal_consumer_enabled=True)
    )
    with TestClient(app_enabled) as client:
        assert client.get("/health").status_code == 200
        assert app_enabled.state.withdrawal_consumer_task is not None
    assert started.is_set()
    assert cancelled is True
    assert app_enabled.state.withdrawal_consumer_task is None


def test_withdrawal_settings_defaults_and_properties() -> None:
    s = Settings(_env_file=None, db_password="pw")
    assert s.event_withdrawal_stream == "identity-events"
    assert s.event_withdrawal_event_type == "UserWithdrawn"
    assert s.event_withdrawal_ignored_type_set == frozenset({"ProfileChanged"})
    assert s.event_withdrawal_result_stream == "withdrawal-results"
    assert s.event_withdrawal_result_event_type == "WithdrawalProcessed"
    assert s.event_withdrawal_dead_stream == "identity-events:combination-service:dead"
    assert s.should_start_withdrawal_consumer is False

    s_redis = Settings(_env_file=None, db_password="pw", redis_url="redis://127.0.0.1:6379/0")
    assert s_redis.should_start_withdrawal_consumer is True


# ---------------------------------------------------------------------------
# 5. Real PostgreSQL 18.7 + Valkey 8.1 Integration Tests
# ---------------------------------------------------------------------------


@pytest.fixture
def pg_sessions():
    url = os.environ.get("GENERATION_TEST_DATABASE_URL")
    if not url:
        if os.environ.get("EVT001_REQUIRE_INTEGRATION") == "1":
            pytest.fail("GENERATION_TEST_DATABASE_URL is required")
        pytest.skip("PostgreSQL integration DB not configured")

    schema = "evt001_test_" + uuid4().hex
    admin = create_engine(url)
    if admin.dialect.name != "postgresql":
        pytest.fail("PostgreSQL required")
    with admin.begin() as conn:
        conn.execute(text(f"CREATE SCHEMA {schema}"))

    engine = create_engine(url, connect_args={"options": f"-csearch_path={schema}"})
    migration_dir = Path(__file__).parents[1] / "migrations"
    migration_files = sorted(migration_dir.glob("*.sql"))
    try:
        with engine.begin() as conn:
            for path in migration_files:
                ddl = path.read_text(encoding="utf-8").replace("combination.", f"{schema}.")
                conn.exec_driver_sql(ddl)
            # Verify 014_withdrawal_inbox.sql is idempotent when re-executed after 013.
            inbox_ddl = (migration_dir / "014_withdrawal_inbox.sql").read_text(encoding="utf-8")
            conn.exec_driver_sql(inbox_ddl.replace("combination.", f"{schema}."))
        yield engine, sessionmaker(autocommit=False, autoflush=False, bind=engine)
    finally:
        engine.dispose()
        with admin.begin() as conn:
            conn.execute(text(f"DROP SCHEMA {schema} CASCADE"))
        admin.dispose()


def _valkey_url() -> str:
    url = os.environ.get("EVT001_TEST_REDIS_URL")
    if not url:
        if os.environ.get("EVT001_REQUIRE_INTEGRATION") == "1":
            pytest.fail("EVT001_TEST_REDIS_URL is required")
        pytest.skip("Valkey integration URL not configured")
    return url


@pytest.mark.asyncio
async def test_postgres_valkey_evt001_end_to_end_and_evt007_publish(pg_sessions) -> None:
    _, sessions = pg_sessions
    redis_url = _valkey_url()
    suffix = uuid4().hex[:8]
    stream = f"identity-events-{suffix}"
    result_stream = f"withdrawal-results-{suffix}"
    combo_stream = f"combination-events-{suffix}"
    group = "combination-service"
    dead_stream = f"{stream}:{group}:dead"

    with sessions() as db:
        withdrawn_ids = seed_user_universe(
            db, "pg-user-withdrawn", "pgw", include_published_outbox=True
        )
        active_ids = seed_user_universe(
            db, "pg-user-active", "pga", include_published_outbox=True
        )
        seed_shared_tables(db, call_log_request_id=withdrawn_ids["req_id"])
        db.commit()

    redis_raw = Redis.from_url(redis_url, decode_responses=False)
    redis_text = Redis.from_url(redis_url, decode_responses=True)
    try:
        handler = UserWithdrawnHandler(sessions)
        consumer = UserWithdrawnStreamConsumer(
            redis_raw,
            handler,
            stream=stream,
            group=group,
            block_ms=50,
            claim_idle_ms=10,
        )
        await consumer.ensure_group()

        event_id = str(uuid4())
        request_id = str(uuid4())
        valid_fields = make_evt001_fields(
            event_id=event_id,
            request_id=request_id,
            user_id="pg-user-withdrawn",
        )
        # 1) Sibling ProfileChanged (ignored)
        await redis_text.xadd(
            stream,
            {
                "eventId": str(uuid4()),
                "eventType": "ProfileChanged",
                "aggregateType": "User",
                "aggregateId": "pg-user-active",
                "aggregateRevision": "1",
                "schemaVersion": "1",
                "occurredAt": "2026-12-29T05:30:00Z",
                "payload": '{"userId":"pg-user-active","changedAt":"2026-12-29T05:30:00Z"}',
            },
        )
        # 2) Schema-invalid EVT-001
        await redis_text.xadd(
            stream,
            {
                "eventId": str(uuid4()),
                "eventType": EVENT_TYPE,
                "aggregateType": "User",
                "aggregateId": "pg-user-withdrawn",
                "aggregateRevision": "1",
                "schemaVersion": "1",
                "occurredAt": "2026-12-29T05:30:00Z",
                "payload": '{"userId":"pg-user-withdrawn"}',  # missing requestId/withdrawnAt
            },
        )
        # 3) Non-UTF-8 raw bytes entry
        await redis_raw.xadd(
            stream,
            {b"eventType": b"UserWithdrawn", b"payload": b"\xff\xfeinvalid"},
        )
        # 4) Valid EVT-001
        await redis_text.xadd(stream, valid_fields)

        processed = await consumer.read_new(block_ms=50)
        assert processed == 4

        # Verify PEL is completely clear (all 4 ACKed).
        pending_info = await redis_text.xpending(stream, group)
        assert pending_info["pending"] == 0

        # Verify dead-letter stream received exactly the 2 invalid entries (not ProfileChanged).
        dead_entries = await redis_text.xrange(dead_stream)
        assert len(dead_entries) == 2
        assert all("originalId" in entry[1] and "error" in entry[1] for entry in dead_entries)

        # Verify PostgreSQL state: withdrawn user 0 rows, active user 100% intact.
        with sessions() as db:
            assert all(
                v == 0 for v in count_user_rows(db, "pg-user-withdrawn", withdrawn_ids).values()
            )
            assert all(v == 1 for v in count_user_rows(db, "pg-user-active", active_ids).values())
            assert db.get(CombinationOutbox, withdrawn_ids["pub_event_id"]) is not None
            assert db.get(AiCallLog, withdrawn_ids["req_id"]) is not None
            assert db.get(InboxEvent, (CONSUMER_NAME, event_id)) is not None

        # Publish outbox to Valkey -> verify EVT-007 reaches withdrawal-results stream!
        pub_settings = Settings(
            _env_file=None,
            db_password="pw",
            event_outbox_stream=combo_stream,
            event_withdrawal_result_stream=result_stream,
        )
        published_ids = await publish_outbox_batch(redis_text, sessions, pub_settings)
        assert len(published_ids) == 2  # active user's EVT-005 + withdrawn user's EVT-007

        result_entries = await redis_text.xrange(result_stream)
        assert len(result_entries) == 1
        env = result_entries[0][1]
        assert env["eventType"] == RESULT_EVENT_TYPE
        assert env["aggregateType"] == RESULT_AGGREGATE_TYPE
        assert env["aggregateId"] == request_id
        assert env["aggregateRevision"] == "2"
        assert env["schemaVersion"] == RESULT_SCHEMA_VERSION
        assert env["occurredAt"].endswith("Z")
        body = json.loads(env["payload"])
        assert body["requestId"] == request_id
        assert body["serviceName"] == RESULT_SERVICE_NAME
        assert body["status"] == RESULT_STATUS_DONE
        assert body["errorCode"] is None
        assert body["processedAt"].endswith("Z")

        # Duplicate redelivery of same eventId -> no-op delete + ACK, requeues SAME EVT-007 eventId.
        first_evt007_id = env["eventId"]
        await redis_text.xadd(stream, valid_fields)
        assert await consumer.read_new(block_ms=50) == 1
        assert (await redis_text.xpending(stream, group))["pending"] == 0
        republished = await publish_outbox_batch(redis_text, sessions, pub_settings)
        assert republished == [first_evt007_id]
        all_results = await redis_text.xrange(result_stream)
        assert len(all_results) == 2
        assert {entry[1]["eventId"] for entry in all_results} == {first_evt007_id}
        with sessions() as db:
            assert (
                db.query(CombinationOutbox)
                .filter(
                    CombinationOutbox.event_type == RESULT_EVENT_TYPE,
                    CombinationOutbox.aggregate_id == request_id,
                )
                .count()
                == 1
            )
    finally:
        await redis_text.delete(stream, dead_stream, result_stream, combo_stream)
        await redis_raw.aclose()
        await redis_text.aclose()


@pytest.mark.asyncio
async def test_postgres_valkey_outage_preserves_pending_then_recovers(pg_sessions) -> None:
    _, sessions = pg_sessions
    redis_url = _valkey_url()
    suffix = uuid4().hex[:8]
    stream = f"identity-events-outage-{suffix}"
    group = "combination-service"
    dead_stream = f"{stream}:{group}:dead"

    with sessions() as db:
        ids = seed_user_universe(db, "pg-outage-user", "pgo")
        db.commit()

    redis_raw = Redis.from_url(redis_url, decode_responses=False)
    redis_text = Redis.from_url(redis_url, decode_responses=True)
    try:
        real_handler = UserWithdrawnHandler(sessions)
        outage_active = True

        class FlakyHandler:
            expected_event_type = EVENT_TYPE

            def handle_envelope(self, envelope):
                if outage_active:
                    raise OperationalError("SELECT 1", {}, Exception("simulated pg outage"))
                return real_handler.handle_envelope(envelope)

        consumer = UserWithdrawnStreamConsumer(
            redis_raw,
            FlakyHandler(),  # type: ignore[arg-type]
            stream=stream,
            group=group,
            max_attempts=3,
            claim_idle_ms=1,
            block_ms=50,
        )
        await consumer.ensure_group()

        event_id = str(uuid4())
        request_id = str(uuid4())
        await redis_text.xadd(
            stream,
            make_evt001_fields(
                event_id=event_id,
                request_id=request_id,
                user_id="pg-outage-user",
            ),
        )

        # Initial read hits outage -> stays pending.
        with pytest.raises(OperationalError):
            await consumer.read_new(block_ms=50)

        # 6 more retries (> max_attempts=3) under outage must NEVER dead-letter.
        for _ in range(6):
            with pytest.raises(OperationalError):
                await consumer.recover_pending()
        assert (await redis_text.xpending(stream, group))["pending"] == 1
        assert await redis_text.xrange(dead_stream) == []

        # Outage clears -> recover_pending processes and ACKs cleanly.
        outage_active = False
        assert await consumer.recover_pending() == 1
        assert (await redis_text.xpending(stream, group))["pending"] == 0
        assert await redis_text.xrange(dead_stream) == []

        with sessions() as db:
            assert all(v == 0 for v in count_user_rows(db, "pg-outage-user", ids).values())
            assert db.get(InboxEvent, (CONSUMER_NAME, event_id)) is not None
    finally:
        await redis_text.delete(stream, dead_stream)
        await redis_raw.aclose()
        await redis_text.aclose()


def test_postgres_mid_transaction_constraint_error_rolls_back_then_recovers(pg_sessions) -> None:
    _, sessions = pg_sessions
    with sessions() as db:
        ids = seed_user_universe(db, "pg-rb-user", "pgrb")
        db.commit()
        # Reject only DONE (aggregate_revision=2) so Tx-3 can record FAILED (aggregate_revision=1).
        db.execute(
            text(
                "ALTER TABLE outbox_event "
                "ADD CONSTRAINT test_evt001_fail_done "
                "CHECK (NOT (event_type = 'WithdrawalProcessed' AND aggregate_revision = 2)) NOT VALID"
            )
        )
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    event_id = str(uuid4())
    request_id = str(uuid4())
    envelope = parse_event_envelope(
        make_evt001_fields(event_id=event_id, request_id=request_id, user_id="pg-rb-user")
    )

    failed = handler.handle_envelope(envelope)
    assert failed.status == RESULT_STATUS_FAILED
    assert failed.error_code == ERR_DATA_INTEGRITY

    with sessions() as db:
        assert db.get(InboxEvent, (CONSUMER_NAME, event_id)) is None
        assert all(v == 1 for v in count_user_rows(db, "pg-rb-user", ids).values())
        tombstone = db.get(WithdrawnUser, "pg-rb-user")
        assert tombstone is not None and tombstone.status == RESULT_STATUS_FAILED
        db.execute(text("ALTER TABLE outbox_event DROP CONSTRAINT test_evt001_fail_done"))
        db.commit()

    recovered = handler.handle_envelope(envelope)
    assert recovered.duplicate is False
    assert recovered.status == RESULT_STATUS_DONE
    with sessions() as db:
        assert db.get(InboxEvent, (CONSUMER_NAME, event_id)) is not None
        assert all(v == 0 for v in count_user_rows(db, "pg-rb-user", ids).values())
        tombstone = db.get(WithdrawnUser, "pg-rb-user")
        assert tombstone is not None and tombstone.status == RESULT_STATUS_DONE


def test_postgres_concurrent_duplicate_delivery_executes_once(pg_sessions) -> None:
    _, sessions = pg_sessions
    with sessions() as db:
        ids = seed_user_universe(db, "pg-conc-user", "pgc")
        db.commit()

    handler = UserWithdrawnHandler(sessions)
    event_id = str(uuid4())
    request_id = str(uuid4())
    envelope = parse_event_envelope(
        make_evt001_fields(event_id=event_id, request_id=request_id, user_id="pg-conc-user")
    )
    barrier = Barrier(4, timeout=10)

    def run_once(_):
        barrier.wait()
        return handler.handle_envelope(envelope)

    with ThreadPoolExecutor(max_workers=4) as pool:
        results = list(pool.map(run_once, range(4)))

    assert sum(not r.duplicate for r in results) == 1
    assert sum(r.duplicate for r in results) == 3
    with sessions() as db:
        assert all(v == 0 for v in count_user_rows(db, "pg-conc-user", ids).values())
        evt007_rows = db.scalars(
            select(CombinationOutbox).where(
                CombinationOutbox.event_type == RESULT_EVENT_TYPE,
                CombinationOutbox.aggregate_id == request_id,
            )
        ).all()
        assert len(evt007_rows) == 1


def test_postgres_concurrent_http_and_worker_races_leave_zero_rows(
    pg_sessions, completed
) -> None:
    """Real PG 18.7 advisory-lock serialization: HTTP save + worker complete racing EVT-001."""
    _, sessions = pg_sessions
    repo = JobRepository(sessions, clock=lambda: 1000.0)
    handler = UserWithdrawnHandler(sessions)
    from tests.test_generation_jobs import accept_sample, provider

    # Seed full DetailContext combination + claimed generation job for "test-user".
    accept_sample(repo)
    claim = repo.claim()
    assert claim is not None

    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    calc_input = parse_calculation_input(claim.snapshot["calculationInput"])
    calc_result = asyncio.run(calculate_combination(calc_input, provider()))
    payload = draft_payload(claim, calc_result)

    combo_id = completed[1].combinationId
    with sessions() as db:
        seed_user_universe(db, "test-user", "pgrace")
        store_completed_combination(db, "test-user", *completed)
        db.commit()

    barrier = Barrier(3, timeout=10)
    envelope = parse_event_envelope(
        make_evt001_fields(
            event_id=str(uuid4()),
            request_id=str(uuid4()),
            user_id="test-user",
        )
    )

    def run_withdrawal():
        barrier.wait()
        return handler.handle_envelope(envelope)

    def run_worker_complete():
        barrier.wait()
        return repo.complete(claim, calc_result, payload)

    def run_http_save():
        barrier.wait()
        with sessions() as db:
            try:
                save_combination(db, combo_id, "test-user", str(uuid4()), 1, True)
                return 200
            except CombinationError as exc:
                return exc.status

    with ThreadPoolExecutor(max_workers=3) as pool:
        f_wd = pool.submit(run_withdrawal)
        f_wk = pool.submit(run_worker_complete)
        f_sv = pool.submit(run_http_save)
        wd_res = f_wd.result(15)
        wk_res = f_wk.result(15)
        sv_status = f_sv.result(15)

    assert wd_res.status == RESULT_STATUS_DONE
    assert wk_res in (True, False)
    assert sv_status in (200, 401)

    # Regardless of which thread won the lock first, after withdrawal finishes ZERO user rows remain.
    with sessions() as db:
        assert db.get(WithdrawnUser, "test-user").status == RESULT_STATUS_DONE
        assert db.query(Shopping).filter(Shopping.owner == "test-user").count() == 0
        assert db.query(Command).filter(Command.owner == "test-user").count() == 0
        assert db.query(CommandClaim).filter(CommandClaim.owner == "test-user").count() == 0
        assert db.query(CardRun).filter(CardRun.owner == "test-user").count() == 0
        assert db.query(GenerationJob).filter(GenerationJob.owner_id == "test-user").count() == 0
        assert (
            db.query(CalculatedCombination)
            .filter(CalculatedCombination.owner_id == "test-user")
            .count()
            == 0
        )
        assert db.query(Combination).filter(Combination.owner == "test-user").count() == 0
        assert (
            db.query(CombinationSaveCommand)
            .filter(CombinationSaveCommand.owner == "test-user")
            .count()
            == 0
        )
        assert (
            db.query(CombinationOutbox)
            .filter(
                CombinationOutbox.event_type == "CombinationSaveRequested",
                CombinationOutbox.published_at.is_(None),
            )
            .count()
            == 0
        )

    # Subsequent HTTP save is deterministically rejected with 401 UNAUTHORIZED.
    with sessions() as db, pytest.raises(CombinationError) as exc_info:
        save_combination(db, "pgrace-combo", "test-user", str(uuid4()), 1, True)
    assert exc_info.value.status == 401
    assert exc_info.value.code == "UNAUTHORIZED"
