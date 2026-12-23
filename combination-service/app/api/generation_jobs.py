"""CMB-010 accept and shared CMB-006 status; CMB-007/011 deliberately deferred."""

import time
from typing import Annotated

from fastapi import APIRouter, Depends, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import sessionmaker

from app.services.job_contracts import (
    JobError,
    SnapshotProvider,
    UnavailableSnapshots,
    validate_snapshot,
)
from app.services.job_repository import JobRepository


class GenerationRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def handle(request):
            try:
                return await handler(request)
            except RequestValidationError:
                raise JobError(400, "VALIDATION_ERROR") from None
            except SQLAlchemyError:
                raise JobError(503, "SERVICE_UNAVAILABLE") from None

        return handle


router = APIRouter(route_class=GenerationRoute)


class GenerateBody(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    requestId: str = Field(min_length=1, max_length=128, pattern=r"^\S(?:.*\S)?$")
    eventCardId: str = Field(min_length=1, max_length=128, pattern=r"^\S(?:.*\S)?$")


def authenticated_owner(request: Request):
    # Reuse #107 once merged. Do NOT recreate gateway authentication here.
    try:
        from app.api.common import owner
    except ModuleNotFoundError:
        raise JobError(503, "COMMON_API_NOT_READY") from None
    value = owner(request)
    if len(value) > 64:
        raise JobError(400, "VALIDATION_ERROR")  # EVT-005 downstream userId constraint
    return value


def command_key(request: Request):
    try:
        from app.api.common import command
    except ModuleNotFoundError:
        raise JobError(503, "COMMON_API_NOT_READY") from None
    return command(request)


def repository(request: Request):
    injected = getattr(request.app.state, "generation_repository", None)
    if injected is not None:
        return injected
    # Compatible with #107 app-specific settings/engine, without modifying its DB module.
    from app.core import database

    engine = (
        database.get_app_engine(request.app)
        if hasattr(database, "get_app_engine")
        else database.get_engine()
    )
    return JobRepository(sessionmaker(bind=engine, expire_on_commit=False))


def snapshots(request: Request):
    return getattr(request.app.state, "generation_snapshots", None) or UnavailableSnapshots()


@router.post("/api/v1/combinations", status_code=202, tags=["combinations"])
def accept(
    body: GenerateBody,
    owner_id: Annotated[str, Depends(authenticated_owner)],
    key: Annotated[str, Depends(command_key)],
    repo: Annotated[JobRepository, Depends(repository)],
    source: Annotated[SnapshotProvider, Depends(snapshots)],
):
    body_dict = body.model_dump()
    existing = repo.existing(owner_id, key, body_dict)
    if existing is None:
        snapshot = validate_snapshot(
            source.resolve(owner_id, body.requestId, body.eventCardId),
            owner_id,
            body_dict,
            time.time(),
        )
        existing = repo.accept(owner_id, key, body_dict, snapshot)
    # A replay still acknowledges the same job; CMB-006 exposes its current terminal state.
    return {
        "success": True,
        "data": {"jobId": existing["jobId"], "status": existing["status"]},
        "error": None,
    }


@router.get("/api/v1/ai-shopping/jobs/{job_id}", tags=["generation-jobs"])
def status(
    job_id: str,
    owner_id: Annotated[str, Depends(authenticated_owner)],
    repo: Annotated[JobRepository, Depends(repository)],
):
    return {"success": True, "data": repo.status(owner_id, job_id), "error": None}


def install_generation_jobs(app):
    @app.exception_handler(JobError)
    async def error(request, exc):
        return JSONResponse(
            {
                "success": False,
                "data": None,
                "error": {"code": exc.code, "message": exc.code.replace("_", " ").lower()},
            },
            status_code=exc.status,
        )

    app.include_router(router)
