"""CMB-010 acceptance, plus CMB-006 status and CMB-007 cancel shared by both job types."""

import time
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Path, Request, Response
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy.orm import sessionmaker

from app.api.common import command, failure, ok, owner, settings
from app.api.shopping import DB, User, commit
from app.core.database import get_app_engine
from app.schemas.openapi import (
    IDEMPOTENCY_KEY_REQUIRED_HEADER,
    AcceptedJobEnvelope,
    GenerationJobStatusEnvelope,
    error_response,
    openapi_extra,
)
from app.services.card_jobs import Jobs, jobs
from app.services.generation_input import CardSnapshots
from app.services.generation_sources import recipe_inputs
from app.services.job_completion import cancel
from app.services.job_contracts import (
    JobError,
    SnapshotProvider,
    UnavailableSnapshots,
    validate_snapshot,
)
from app.services.job_repository import JobRepository
from app.services.withdrawal_guard import ensure_user_not_withdrawn, user_withdrawal_lock

router = APIRouter()


class GenerateBody(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    requestId: str = Field(min_length=1, max_length=128, pattern=r"^\S(?:.*\S)?$")
    eventCardId: str = Field(min_length=1, max_length=128, pattern=r"^\S(?:.*\S)?$")


def authenticated_owner(request: Request):
    value = owner(request)
    if len(value) > 64:
        raise JobError(400, "VALIDATION_ERROR")  # EVT-005 downstream userId constraint
    return value


def repository(request: Request):
    injected = getattr(request.app.state, "generation_repository", None)
    if injected is not None:
        return injected
    return JobRepository(sessionmaker(bind=get_app_engine(request.app), expire_on_commit=False))


def snapshots(request: Request):
    injected = getattr(request.app.state, "generation_snapshots", None)
    if injected is not None:
        return injected
    inputs = recipe_inputs(settings(request))
    return CardSnapshots(jobs(request), inputs) if inputs else UnavailableSnapshots()


@router.post(
    "/api/v1/combinations",
    status_code=202,
    tags=["Combinations"],
    summary="CMB-010 선택한 기획전 카드로 조합 생성 요청",
    description=(
        "확정된 AI 장보기 요청의 기획전 카드(`eventCardId`)를 선택해 조합 비동기 생성 작업을 접수합니다. "
        "`Idempotency-Key`(UUID) 헤더가 필수이며, 반환된 `jobId`로 CMB-006에서 진행 상태와 `resultId`(조합 ID)를 조회합니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IDEMPOTENCY_KEY_REQUIRED_HEADER],
        examples={
            "create_from_event_card": {
                "summary": "기획전 카드 선택 후 조합 생성 요청",
                "value": {
                    "requestId": "550e8400-e29b-41d4-a716-446655440000",
                    "eventCardId": "660e8400-e29b-41d4-a716-446655440001",
                },
            }
        },
    ),
    responses={
        202: {
            "model": AcceptedJobEnvelope,
            "description": "조합 생성 작업 접수 완료",
        },
        400: error_response(
            "Idempotency-Key 누락·형식 오류 또는 생성 입력 스냅샷 오류",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 요청 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "선택한 기획전 카드 또는 요청을 찾을 수 없음",
            "EVENT_CARD_NOT_FOUND",
            "선택한 카드나 확정 조건을 찾을 수 없습니다.",
        ),
        409: error_response(
            "조건 미확정 또는 조합 생성 요청 충돌",
            "CONDITIONS_NOT_CONFIRMED",
            "카드의 확정 조건이 변경되었거나 아직 확정되지 않았습니다.",
        ),
        422: error_response(
            "동일 Idempotency-Key로 다른 요청 본문 전송",
            "COMMAND_PAYLOAD_MISMATCH",
            "멱등성 요청 내용이 기존 요청과 다릅니다.",
        ),
        503: error_response(
            "조합 생성 입력 준비 미완료 또는 일시적 서비스 장애",
            "GENERATION_INPUT_NOT_READY",
            "조합 생성 준비가 완료되지 않았습니다.",
        ),
    },
)
def accept(
    body: GenerateBody,
    owner_id: Annotated[str, Depends(authenticated_owner)],
    key: Annotated[str, Depends(command)],
    repo: Annotated[JobRepository, Depends(repository)],
    source: Annotated[SnapshotProvider, Depends(snapshots)],
):
    body_dict = body.model_dump()
    existing = repo.existing(owner_id, key, body_dict)
    if existing is None:
        existing = repo.accept_from(
            owner_id,
            key,
            body_dict,
            lambda db: validate_snapshot(
                source.resolve(db, owner_id, body.requestId, body.eventCardId),
                owner_id,
                body_dict,
                time.time(),
            ),
        )
    # A replay still acknowledges the same job; CMB-006 exposes its current terminal state.
    return {
        "success": True,
        "data": {"jobId": existing["jobId"], "status": existing["status"]},
        "error": None,
    }


@router.get(
    "/api/v1/ai-shopping/jobs/{jobId}",
    tags=["Generation Jobs"],
    summary="CMB-006 비동기 생성 작업 상태 조회",
    description=(
        "기획전 카드 생성(CMB-004) 또는 조합 생성(CMB-010) 비동기 작업의 상태, 진행 단계(`stage`), "
        "완료 결과 ID(`resultId`), 오류 코드(`errorCode`)를 조회합니다."
    ),
    responses={
        200: {
            "model": GenerationJobStatusEnvelope,
            "description": "생성 작업 상태 조회 성공",
        },
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        404: error_response("작업을 찾을 수 없음", "JOB_NOT_FOUND", "작업을 찾을 수 없습니다."),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def status(
    jobId: Annotated[str, Path(description="생성 작업 ID (UUID)")],
    owner_id: Annotated[str, Depends(owner)],
    repo: Annotated[JobRepository, Depends(repository)],
    card_jobs: Annotated[Jobs, Depends(jobs)],
):
    return ok(repo.status(owner_id, jobId, card_jobs))


@router.delete(
    "/api/v1/ai-shopping/jobs/{jobId}",
    status_code=204,
    response_class=Response,
    tags=["Generation Jobs"],
    summary="CMB-007 진행 중인 생성 작업 취소",
    description=(
        "실행 중(`RUNNING`)인 기획전 카드 생성 또는 조합 생성 작업을 취소합니다. "
        "이미 완료·실패·취소된 작업은 `409 JOB_ALREADY_FINISHED`를 반환합니다."
    ),
    responses={
        204: {"description": "생성 작업 취소 완료 (응답 본문 없음)"},
        400: error_response("유효하지 않은 jobId 형식", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        404: error_response("작업을 찾을 수 없음", "JOB_NOT_FOUND", "작업을 찾을 수 없습니다."),
        409: error_response(
            "이미 종료된 작업은 취소할 수 없음",
            "JOB_ALREADY_FINISHED",
            "이미 종료된 작업입니다.",
        ),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
def cancel_job(
    jobId: Annotated[UUID, Path(description="취소할 생성 작업 ID (UUID)")],
    user: User,
    db: DB,
    repo: Annotated[JobRepository, Depends(repository)],
    card_jobs: Annotated[Jobs, Depends(jobs)],
):
    # Same lookup order as the status query: combination jobs first, then event-card jobs.
    if not repo.cancel(user, str(jobId)):
        with user_withdrawal_lock(db, user):
            ensure_user_not_withdrawn(db, user)
            cancel(db, card_jobs, jobId, user)
            commit(db)
    return Response(status_code=204)


def install_generation_jobs(app):
    @app.exception_handler(JobError)
    async def error(request, exc):
        return failure(exc.status, exc.code)

    app.include_router(router)
