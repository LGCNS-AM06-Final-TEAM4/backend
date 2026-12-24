"""CMB-010 acceptance, plus CMB-006 status and CMB-007 cancel shared by both job types."""

import time
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Request, Response
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy.orm import sessionmaker

from app.api.common import command, failure, ok, owner, settings
from app.api.shopping import DB, User, commit
from app.core.database import get_app_engine
from app.services.card_jobs import Jobs, jobs
from app.services.generation_input import CardSnapshots
from app.services.generation_samples import sample_data
from app.services.job_completion import cancel
from app.services.job_contracts import (
    JobError,
    SnapshotProvider,
    UnavailableSnapshots,
    validate_snapshot,
)
from app.services.job_repository import JobRepository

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
    if settings(request).generation_sample_data:
        return CardSnapshots(jobs(request), sample_data())
    return UnavailableSnapshots()


@router.post("/api/v1/combinations", status_code=202, tags=["combinations"])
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


@router.get("/api/v1/ai-shopping/jobs/{job_id}", tags=["generation-jobs"])
def status(
    job_id: str,
    owner_id: Annotated[str, Depends(owner)],
    repo: Annotated[JobRepository, Depends(repository)],
    card_jobs: Annotated[Jobs, Depends(jobs)],
):
    return ok(repo.status(owner_id, job_id, card_jobs))


@router.delete(
    "/api/v1/ai-shopping/jobs/{jobId}",
    status_code=204,
    response_class=Response,
    tags=["generation-jobs"],
)
def cancel_job(
    jobId: UUID,
    user: User,
    db: DB,
    repo: Annotated[JobRepository, Depends(repository)],
    card_jobs: Annotated[Jobs, Depends(jobs)],
):
    # Same lookup order as the status query: combination jobs first, then event-card jobs.
    if not repo.cancel(user, str(jobId)):
        cancel(db, card_jobs, jobId, user)
        commit(db)
    return Response(status_code=204)


def install_generation_jobs(app):
    @app.exception_handler(JobError)
    async def error(request, exc):
        return failure(exc.status, exc.code)

    app.include_router(router)
