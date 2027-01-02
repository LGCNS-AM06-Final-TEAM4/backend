import asyncio
import hashlib
import json
import logging
from contextlib import contextmanager
from copy import deepcopy
from threading import Lock
from time import time
from typing import Annotated
from uuid import UUID, uuid4

from fastapi import APIRouter, Depends, Path, Request
from fastapi.concurrency import run_in_threadpool
from openai import OpenAIError
from sqlalchemy import delete, text
from sqlalchemy.exc import IntegrityError, OperationalError
from sqlalchemy.orm import Session

from app.api.common import Problem, command, ok, owner, settings
from app.core.database import get_db
from app.core.metrics import record_ai_call
from app.models.shopping import AiCallLog, Command, CommandClaim, Shopping
from app.schemas.openapi import (
    IDEMPOTENCY_KEY_CONDITIONAL_HEADER,
    ShoppingRequestEnvelope,
    error_response,
    openapi_extra,
)
from app.schemas.shopping import Change, Conditions, ShoppingInput
from app.services import household, shopping_extract
from app.services.withdrawal_guard import ensure_user_not_withdrawn, user_withdrawal_lock

User = Annotated[str, Depends(owner)]
DB = Annotated[object, Depends(get_db)]
Config = Annotated[object, Depends(settings)]
router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI Shopping"])


_local_locks_guard = Lock()
_local_locks: dict[tuple[int, str, str], tuple[Lock, int]] = {}
LOCK_TIMEOUT_SQLSTATES = frozenset({"55P03", "57014"})


def _is_lock_timeout(exc: OperationalError) -> bool:
    cause = getattr(exc, "orig", None)
    sqlstate = getattr(cause, "sqlstate", None) or getattr(cause, "pgcode", None)
    return sqlstate in LOCK_TIMEOUT_SQLSTATES


def local_state_hash(row: Shopping) -> str:
    state = {
        "payload": {
            k: v for k, v in row.payload.items() if k not in ("_version", "defaultHeadcount")
        },
        "dirty_count": bool(row.dirty_count),
    }
    encoded = json.dumps(state, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(encoded.encode()).hexdigest()


def missing(c):
    return [k.upper() for k in ("situation", "headcount") if c[k] is None]


def check_count(count):
    if count is not None and not 1 <= count <= 20:
        raise Problem(400, "HEADCOUNT_OUT_OF_RANGE")


def command_lock_keys(user: str, key: str) -> tuple[int, int]:
    digest = hashlib.sha256(f"ai_shopping_command\0{user}\0{key}".encode()).digest()
    return (
        int.from_bytes(digest[0:4], "big", signed=True),
        int.from_bytes(digest[4:8], "big", signed=True),
    )


@contextmanager
def command_lock(db: Session, user: str, key: str | None):
    if not key:
        yield
        return
    bind = db.get_bind()
    if bind.dialect.name == "postgresql":
        k1, k2 = command_lock_keys(user, key)
        try:
            try:
                db.execute(
                    text("SELECT pg_advisory_xact_lock(CAST(:k1 AS integer), CAST(:k2 AS integer))"),
                    {"k1": k1, "k2": k2},
                )
            except OperationalError as exc:
                if db.in_transaction():
                    db.rollback()
                if _is_lock_timeout(exc):
                    raise Problem(503, "SERVICE_UNAVAILABLE") from None
                raise
            yield
        finally:
            if db.in_transaction():
                db.rollback()
        return

    engine = getattr(bind, "engine", bind)
    lock_id = (id(engine), user, key)
    with _local_locks_guard:
        lock, waiters = _local_locks.get(lock_id, (None, 0))
        if lock is None:
            lock = Lock()
        _local_locks[lock_id] = (lock, waiters + 1)
    lock.acquire()
    try:
        yield
    finally:
        try:
            if db.in_transaction():
                db.rollback()
        finally:
            lock.release()
            with _local_locks_guard:
                current_lock, waiters = _local_locks[lock_id]
                if waiters <= 1:
                    del _local_locks[lock_id]
                else:
                    _local_locks[lock_id] = (current_lock, waiters - 1)


def owned(db, rid, user, lock=False):
    try:
        row = db.get(
            Shopping,
            str(rid),
            with_for_update=lock,
            populate_existing=lock,
        )
    except OperationalError as exc:
        if lock and _is_lock_timeout(exc):
            if db.in_transaction():
                db.rollback()
            raise Problem(503, "SERVICE_UNAVAILABLE") from None
        raise
    if not row or row.expires <= time():
        raise Problem(404, "REQUEST_NOT_FOUND")
    if row.owner != user:
        raise Problem(403, "FORBIDDEN")
    return row


def view(row):
    return {k: v for k, v in row.payload.items() if not k.startswith("_")}


def replay(db, user, key, rid, body):
    if not key:
        return None
    prev = db.get(Command, (user, key), populate_existing=True)
    if prev and (prev.request_id != str(rid) or prev.body != body):
        raise Problem(422, "COMMAND_PAYLOAD_MISMATCH")
    return deepcopy(prev.response) if prev else None


def check_claim(db, user, key, rid, body):
    if not key:
        return None
    claim = db.get(CommandClaim, (user, key), populate_existing=True)
    if claim and (claim.request_id != str(rid) or claim.body != body):
        raise Problem(422, "COMMAND_PAYLOAD_MISMATCH")
    if claim and claim.fingerprint.get("conflicted") is True:
        raise Problem(409, "VERSION_CONFLICT")
    return claim


def persist_claim(db: Session, user: str, key: str, rid: str, body: dict, fingerprint: dict):
    """Durably claim (owner, key) on the caller's single DB session before Preference mutation.

    Isolated from ai_shopping_command so legacy instances cannot replay an incomplete claim.
    """
    db.add(
        CommandClaim(
            owner=user,
            key=key,
            request_id=rid,
            body=body,
            fingerprint=fingerprint,
        )
    )
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        existing = db.get(CommandClaim, (user, key), populate_existing=True)
        if existing is not None:
            if existing.request_id != rid or existing.body != body:
                raise Problem(422, "COMMAND_PAYLOAD_MISMATCH") from None
            if existing.fingerprint.get("conflicted") is True:
                raise Problem(409, "VERSION_CONFLICT") from None
            return
        if replay(db, user, key, rid, body) is not None:
            return
        raise Problem(409, "VERSION_CONFLICT") from None


def commit(db):
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        raise Problem(409, "VERSION_CONFLICT")


def commit_command(db, user, key, rid, body):
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        if prior := replay(db, user, key, rid, body):
            return prior
        raise Problem(409, "VERSION_CONFLICT")
    return None


def record_call(engine, rid, metrics):
    try:
        with Session(engine) as session:
            session.add(AiCallLog(request_id=rid, **metrics))
            session.commit()
    except Exception:  # noqa: BLE001 - telemetry must never invalidate a shopping request
        logging.getLogger(__name__).warning("ai_call_log write failed for %s", rid)


def _check_not_withdrawn_and_release(db: Session, user: str) -> None:
    try:
        ensure_user_not_withdrawn(db, user)
    finally:
        if db.in_transaction():
            db.rollback()


def _persist_shopping_request(db: Session, user: str, row: Shopping) -> None:
    with user_withdrawal_lock(db, user):
        ensure_user_not_withdrawn(db, user)
        db.add(row)
        commit(db)


@router.post(
    "/requests",
    status_code=201,
    summary="CMB-001 AI 장보기 조건 추출 요청",
    description=(
        "자연어 발화(텍스트 또는 STT 결과)에서 상황·인원·날짜·예산·요리·제외/알레르기·조리시간 조건을 "
        "추출하고 새 AI 장보기 요청을 생성합니다. 상황(`SITUATION`) 또는 인원(`HEADCOUNT`)이 누락된 경우 "
        "`missingFields`에 표시되며 CMB-003으로 보완·확정할 수 있습니다."
    ),
    openapi_extra=openapi_extra(
        examples={
            "normal_complete": {
                "summary": "정상 입력 (필수 조건 모두 포함)",
                "value": {
                    "inputType": "TEXT",
                    "utterance": "이번 주 토요일 저녁 집들이 4명 3만원 예산으로 파스타 만들 건데 우유 알레르기 있어요",
                    "cookMode": "COOK",
                },
            },
            "missing_headcount": {
                "summary": "인원 누락 입력 (CMB-003 보완 시나리오 1단계)",
                "value": {
                    "inputType": "TEXT",
                    "utterance": "주말 캠핑 가서 먹을 바비큐랑 간편 요리 준비해 줘",
                    "cookMode": "COOK",
                },
            },
            "voice_prepared": {
                "summary": "음성 전사 결과 + 간편식 모드",
                "value": {
                    "inputType": "VOICE",
                    "utterance": "생일 파티 3명 5만원 이하로 간편하게 차릴 음식 추천해 줘",
                    "cookMode": "PREPARED",
                },
            },
        }
    ),
    responses={
        201: {
            "model": ShoppingRequestEnvelope,
            "description": "AI 장보기 조건 추출 성공",
        },
        400: error_response(
            "입력 형식 오류 또는 인원 범위 초과(1~20명)",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        409: error_response(
            "요청 저장 충돌",
            "VERSION_CONFLICT",
            "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요.",
        ),
        502: error_response(
            "AI 조건 추출 응답 실패 (실패 요청은 FAILED 상태로 저장되며 requestId 반환)",
            "AI_RESPONSE_FAILED",
            "ai response failed",
            extra={"requestId": "550e8400-e29b-41d4-a716-446655440000"},
        ),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
        504: error_response(
            "AI 조건 추출 시간 초과 (실패 요청은 FAILED 상태로 저장되며 requestId 반환)",
            "AI_TIMEOUT",
            "ai timeout",
            extra={"requestId": "550e8400-e29b-41d4-a716-446655440000"},
        ),
    },
)
async def create(body: ShoppingInput, user: User, cfg: Config, db: DB):
    await run_in_threadpool(_check_not_withdrawn_and_release, db, user)
    rid = str(uuid4())
    failure = None
    metrics = {}
    try:
        c = await asyncio.wait_for(
            shopping_extract.extract(body.utterance, cfg, metrics), timeout=10
        )
        check_count(c.headcount)
    except shopping_extract.TooManyTerms as exc:
        raise Problem(400, "VALIDATION_ERROR") from exc
    except (TimeoutError, OpenAIError, ValueError, IndexError) as exc:
        failure = (
            Problem(504, "AI_TIMEOUT", requestId=rid)
            if isinstance(exc, TimeoutError)
            else Problem(502, "AI_RESPONSE_FAILED", requestId=rid)
        )
        c = Conditions()
    finally:
        if metrics:
            if failure and failure.status == 504:
                metrics["status"] = "TIMEOUT"
            record_ai_call("extract", metrics)
            await run_in_threadpool(record_call, db.get_bind(), rid, metrics)
    default, version = await run_in_threadpool(household.defaults, cfg, user)
    data = c.model_dump(mode="json")
    payload = {
        "requestId": rid,
        "utterance": body.utterance,
        "cookMode": body.cookMode,
        "conditions": data,
        "mentionedFields": list(c.model_dump(exclude_defaults=True, exclude={"situationCode"})),
        "missingFields": missing(data),
        "defaultHeadcount": default,
        "status": "FAILED" if failure else "EXTRACTED",
        "_version": version,
    }
    row = Shopping(id=rid, owner=user, payload=payload, expires=time() + 86400)
    result = view(row)
    await run_in_threadpool(_persist_shopping_request, db, user, row)
    if failure:
        raise failure
    return ok(result)


@router.get(
    "/requests/{requestId}",
    summary="CMB-002 AI 장보기 요청 및 추출 조건 조회",
    description="생성된 AI 장보기 요청의 현재 조건, 누락 필수 필드, 기본 인원 및 상태(`EXTRACTED`/`CONFIRMED`/`FAILED`)를 조회합니다.",
    responses={
        200: {
            "model": ShoppingRequestEnvelope,
            "description": "AI 장보기 요청 조회 성공",
        },
        400: error_response("유효하지 않은 requestId 형식", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 요청 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("요청을 찾을 수 없거나 만료됨", "REQUEST_NOT_FOUND", "request not found"),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def get_request(
    requestId: Annotated[UUID, Path(description="AI 장보기 요청 ID (UUID)")],
    user: User,
    db: DB,
):
    ensure_user_not_withdrawn(db, user)
    return ok(view(owned(db, requestId, user)))


@router.patch(
    "/requests/{requestId}/conditions",
    summary="CMB-003 AI 장보기 조건 보완 및 확정",
    description=(
        "추출된 조건을 보완하거나 확정(`confirm: true`)합니다. "
        "`confirm: true` 확정 시 인원(`headcount`)을 변경했거나 `headcount`/`saveHeadcountAsDefault`를 "
        "함께 전달하면 `Idempotency-Key`(UUID) 헤더가 필수입니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IDEMPOTENCY_KEY_CONDITIONAL_HEADER],
        examples={
            "confirm_normal": {
                "summary": "정상 조건 바로 확정 (인원 미변경 시 Idempotency-Key 생략 가능)",
                "value": {"confirm": True},
            },
            "fill_missing_headcount_and_confirm": {
                "summary": "누락 인원 보완 및 확정 (시나리오 2단계, Idempotency-Key 필수)",
                "value": {
                    "headcount": 4,
                    "confirm": True,
                    "saveHeadcountAsDefault": False,
                },
            },
            "edit_conditions_only": {
                "summary": "조건 일부 보완 (확정 전)",
                "value": {
                    "headcount": 4,
                    "budget": {"type": "UNDER_30000", "amountKrw": 30000},
                    "excludes": ["새우"],
                },
            },
        },
    ),
    responses={
        200: {
            "model": ShoppingRequestEnvelope,
            "description": "조건 보완 또는 확정 성공",
        },
        400: error_response(
            "입력값 오류, 인원 범위 초과(1~20), 또는 확정 시 필수 Idempotency-Key 누락",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 요청 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("요청을 찾을 수 없거나 만료됨", "REQUEST_NOT_FOUND", "request not found"),
        409: error_response(
            "FAILED 상태 요청, 상황(situation) 누락, 또는 동시 수정 충돌",
            "SITUATION_MISSING",
            "situation missing",
        ),
        422: error_response(
            "동일 Idempotency-Key로 다른 요청 본문 전송",
            "COMMAND_PAYLOAD_MISMATCH",
            "멱등성 요청 내용이 기존 요청과 다릅니다.",
        ),
        503: error_response(
            "일시적 서비스 장애 또는 기본 인원 저장 결과 미확정",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def patch(
    requestId: Annotated[UUID, Path(description="AI 장보기 요청 ID (UUID)")],
    body: Change,
    request: Request,
    user: User,
    db: DB,
    cfg: Config,
):
    data = body.model_dump(mode="json", exclude_unset=True)
    key = command(request) if request.headers.getlist("Idempotency-Key") else None
    for phase in range(2):
        with command_lock(db, user, key), user_withdrawal_lock(db, user):
            ensure_user_not_withdrawn(db, user)
            row = owned(db, requestId, user, True)
            if prior := replay(db, user, key, requestId, data):
                return ok(prior)
            claim = check_claim(db, user, key, requestId, data)
            p = row.payload.copy()
            if p["status"] == "FAILED":
                raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
            if not data or ("headcount" in data and body.headcount is None):
                raise Problem(400, "VALIDATION_ERROR")
            check_count(body.headcount)
            fields = body.model_fields_set - {"confirm", "saveHeadcountAsDefault"}
            changes = body.model_dump(mode="json", include=fields)
            c = {**p["conditions"], **changes}
            dirty_count = row.dirty_count or (
                "headcount" in changes and c["headcount"] != p["conditions"]["headcount"]
            )
            requires_confirm_key = body.confirm and (
                dirty_count or "saveHeadcountAsDefault" in data or "headcount" in data
            )
            needs_pref = False
            if body.confirm:
                if not c["situation"]:
                    raise Problem(409, "SITUATION_MISSING")
                if c["headcount"] is None:
                    raise Problem(400, "VALIDATION_ERROR")
                if requires_confirm_key:
                    key = command(request)
                    needs_pref = (
                        claim is not None
                        or body.saveHeadcountAsDefault
                        or (
                            "saveHeadcountAsDefault" in data
                            and (
                                cfg.household_read_url
                                or cfg.household_write_url
                                or p["defaultHeadcount"] is not None
                            )
                        )
                    )
            if needs_pref and claim is None:
                if phase != 0:
                    raise Problem(503, "SAVE_RESULT_UNKNOWN")
                expected_version = p.get("_version")
                if expected_version is None:
                    expected_version = household.current_version(cfg, user)
                count = c["headcount"] if body.saveHeadcountAsDefault else None
                fingerprint = {
                    "headcount": count,
                    "version": expected_version,
                    "save_default": bool(body.saveHeadcountAsDefault),
                    "base_state_hash": local_state_hash(row),
                    "base_revision": row.revision,
                }
                persist_claim(db, user, key, row.id, data, fingerprint)
                continue
            if needs_pref and claim.fingerprint.get("version") is None:
                if phase != 0:
                    raise Problem(503, "SAVE_RESULT_UNKNOWN")
                resolved_version = p.get("_version")
                if resolved_version is None:
                    resolved_version = household.current_version(cfg, user)
                claim.fingerprint = {
                    **claim.fingerprint,
                    "version": resolved_version,
                }
                commit(db)
                continue
            pref_count = None
            pref_version = None
            pref_new_version = None
            if needs_pref:
                pref_count = claim.fingerprint["headcount"]
                pref_version = claim.fingerprint["version"]
                try:
                    pref_new_version = household.update_default(
                        cfg, user, key, pref_count, pref_version
                    )
                except Problem as exc:
                    if exc.status == 409:
                        p["defaultHeadcount"], p["_version"] = household.defaults(cfg, user)
                        row.payload = p
                        claim.fingerprint = {
                            **claim.fingerprint,
                            "conflicted": True,
                        }
                        commit(db)
                    raise
            local_unchanged = claim is None or (
                row.revision == claim.fingerprint.get("base_revision")
                and local_state_hash(row) == claim.fingerprint.get("base_state_hash")
            )
            if not local_unchanged:
                if needs_pref and p.get("_version") in (None, pref_version):
                    p["_version"] = pref_new_version
                    p["defaultHeadcount"] = pref_count
                    row.payload = p
            else:
                if needs_pref:
                    p["_version"] = pref_new_version
                    p["defaultHeadcount"] = pref_count
                if requires_confirm_key:
                    dirty_count = False
                p.update(
                    conditions=c,
                    missingFields=missing(c),
                    status="CONFIRMED" if body.confirm else "EXTRACTED",
                )
                row.payload = p
                row.dirty_count = dirty_count
                row.revision += 1
            result = view(row)
            if key:
                if claim is not None:
                    db.execute(
                        delete(CommandClaim).where(
                            CommandClaim.owner == user,
                            CommandClaim.key == key,
                        )
                    )
                db.add(
                    Command(owner=user, key=key, request_id=row.id, body=data, response=result)
                )
                if prior := commit_command(db, user, key, requestId, data):
                    return ok(prior)
            else:
                commit(db)
            return ok(result)
    raise Problem(503, "SAVE_RESULT_UNKNOWN")
