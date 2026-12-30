from copy import deepcopy
from datetime import date
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, BackgroundTasks, Path, Request

from app.api.common import Problem, command, ok
from app.api.shopping import DB, User, check_claim, command_lock, commit_command, owned, replay
from app.models.shopping import Command
from app.schemas.openapi import (
    IDEMPOTENCY_KEY_REQUIRED_HEADER,
    AcceptedJobEnvelope,
    EventCardsEnvelope,
    error_response,
    openapi_extra,
)
from app.services.card_jobs import Snapshot, card_job, current_cards, jobs
from app.services.withdrawal_guard import ensure_user_not_withdrawn, user_withdrawal_lock

router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI Shopping"])
PATH = "/requests/{requestId}/event-cards"


@router.post(
    PATH,
    status_code=202,
    summary="CMB-004 AI 기획전 카드 생성 요청",
    description=(
        "조건이 확정(`CONFIRMED`)된 AI 장보기 요청을 기반으로 기획전 카드 비동기 생성 작업을 접수합니다. "
        "`Idempotency-Key`(UUID) 헤더가 필수이며, 반환된 `jobId`로 CMB-006에서 상태를 조회할 수 있습니다. "
        "조리모드(`PREPARED`)는 판매 중인 밀키트·완제품을 카드로 추천하며 이미지를 생성하지 않습니다."
    ),
    openapi_extra=openapi_extra(headers=[IDEMPOTENCY_KEY_REQUIRED_HEADER]),
    responses={
        202: {
            "model": AcceptedJobEnvelope,
            "description": "기획전 카드 생성 작업 접수 완료",
        },
        400: error_response(
            "Idempotency-Key 누락·형식 오류 또는 잘못된 requestId",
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
            "조건 미확정(CONDITIONS_NOT_CONFIRMED) 또는 이미 실행 중인 카드 생성 작업 존재(JOB_ALREADY_RUNNING)",
            "CONDITIONS_NOT_CONFIRMED",
            "카드의 확정 조건이 변경되었거나 아직 확정되지 않았습니다.",
        ),
        422: error_response(
            "동일 Idempotency-Key로 다른 요청/리비전 재전송",
            "COMMAND_PAYLOAD_MISMATCH",
            "멱등성 요청 내용이 기존 요청과 다릅니다.",
        ),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def generate(
    tasks: BackgroundTasks,
    requestId: Annotated[UUID, Path(description="조건이 확정된 AI 장보기 요청 ID (UUID)")],
    request: Request,
    user: User,
    db: DB,
):
    key = command(request)
    with command_lock(db, user, key), user_withdrawal_lock(db, user):
        ensure_user_not_withdrawn(db, user)
        row = owned(db, requestId, user, True)
        p = row.payload
        if p["status"] != "CONFIRMED":
            raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
        body = {"action": "EVENT_CARDS", "revision": row.revision}
        if prior := replay(db, user, key, requestId, body):
            return ok(prior)
        check_claim(db, user, key, requestId, body)
        backend = jobs(request)
        previous = card_job(db, backend, row)
        if previous and previous.status == "RUNNING":
            raise Problem(409, "JOB_ALREADY_RUNNING")
        snapshot = Snapshot(
            user, row.id, row.revision, deepcopy(p["conditions"]), p["utterance"], p["cookMode"]
        )
        result = {"jobId": str(backend.start_cards(db, snapshot, key)), "status": "RUNNING"}
        # Remember the last successful run under the request lock. Cancel never rewrites the request.
        payload = {**p, "_cardJob": result["jobId"]}
        if previous and previous.snapshot.revision == row.revision:
            if previous.status == "SUCCEEDED":
                payload["_lastSuccessfulCardJob"] = str(previous.job_id)
        else:
            payload.pop("_lastSuccessfulCardJob", None)
        row.payload = payload
        db.add(Command(owner=user, key=key, request_id=row.id, body=body, response=result))
        engine = db.get_bind()
        if prior := commit_command(db, user, key, requestId, body):
            return ok(prior)
    execute = getattr(backend, "execute", None)
    if execute:
        tasks.add_task(execute, engine, UUID(result["jobId"]), snapshot)
    return ok(result)


def chips(conditions):
    values = []
    if conditions.get("date"):
        day = date.fromisoformat(conditions["date"])
        label = f"{day.month}/{day.day} {'월화수목금토일'[day.weekday()]}"
        values.append({"field": "date", "label": label})
    values.append({"field": "headcount", "label": f"{conditions['headcount']}인분"})
    return values


@router.get(
    PATH,
    summary="CMB-005 생성된 기획전 카드 목록 조회",
    description=(
        "현재 확정 조건에 대해 생성 완료된 기획전 카드 목록(0~4장)과 조건 요약 칩을 조회합니다. "
        "아직 생성 완료되지 않았거나 조건이 변경된 경우 `404 EVENT_CARDS_NOT_READY`를 반환합니다."
    ),
    responses={
        200: {
            "model": EventCardsEnvelope,
            "description": "기획전 카드 목록 조회 성공",
        },
        400: error_response("유효하지 않은 requestId 형식", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 요청 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "요청을 찾을 수 없거나 기획전 카드가 아직 준비되지 않음",
            "EVENT_CARDS_NOT_READY",
            "event cards not ready",
        ),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def get_cards(
    requestId: Annotated[UUID, Path(description="AI 장보기 요청 ID (UUID)")],
    request: Request,
    user: User,
    db: DB,
):
    ensure_user_not_withdrawn(db, user)
    row = owned(db, requestId, user)
    cards = current_cards(db, jobs(request), row) if row.payload.get("_cardJob") else None
    if cards is None:
        raise Problem(404, "EVENT_CARDS_NOT_READY")
    return ok(
        {
            "utterance": row.payload["utterance"],
            "conditionChips": chips(row.payload["conditions"]),
            "totalCount": len(cards),  # 0 to 4
            "cards": [c.model_dump(mode="json") for c in cards],
        }
    )


def selected_card(db, backend, user: str, request_id: UUID, event_card_id: str):
    """CMB-010 calls this inside its acceptance transaction, before releasing the lock."""
    row = owned(db, request_id, user, True)
    if row.payload["status"] != "CONFIRMED":
        raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
    for card in current_cards(db, backend, row) or ():
        if card.eventCardId == event_card_id:
            return card, row.revision, deepcopy(row.payload["conditions"])
    raise Problem(404, "EVENT_CARD_NOT_FOUND")
