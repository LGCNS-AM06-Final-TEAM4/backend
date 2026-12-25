from hmac import compare_digest
from typing import Annotated

from fastapi import APIRouter, Depends, Query, Request
from starlette.concurrency import run_in_threadpool

from app.api.combination_details import Database, Owner, expected_version
from app.api.common import command
from app.core.config import Settings, get_settings
from app.schemas.combination_detail import CombinationSave
from app.services.combination_editor import (
    CombinationError,
    combination_snapshot,
    save_combination,
)

router = APIRouter(prefix="/api/v1/combinations", tags=["combinations"])
internal_router = APIRouter(prefix="/internal/v1/combinations", tags=["internal-combinations"])


def public_settings(request: Request) -> Settings:
    return (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )


def internal_settings(request: Request) -> Settings:
    settings = public_settings(request)
    keys = request.headers.getlist("X-Internal-Key")
    configured = settings.internal_key.strip()
    if (
        not configured
        or configured.startswith("replace-with-")
        or len(keys) != 1
        or not compare_digest(keys[0].encode(), configured.encode())
    ):
        raise CombinationError(401, "UNAUTHORIZED")
    return settings


@router.put("/{combinationId}/saved", summary="CMB-018 조합 저장")
async def save(
    combinationId: str,
    body: CombinationSave,
    request: Request,
    owner_id: Owner,
    db: Database,
):
    key = await run_in_threadpool(command, request)
    version = expected_version(request)
    result = await run_in_threadpool(
        save_combination,
        db,
        combinationId,
        owner_id,
        key,
        version,
        body.saved,
    )
    return {
        "success": True,
        "data": result,
        "error": None,
    }


@internal_router.get("/{combinationId}/snapshot", summary="CMB-I01 조합 스냅샷")
async def snapshot(
    combinationId: str,
    userId: Annotated[str, Query(min_length=1, max_length=128)],
    db: Database,
    settings: Annotated[Settings, Depends(internal_settings)],
):
    del settings
    result = await run_in_threadpool(
        combination_snapshot,
        db,
        combinationId,
        userId,
    )
    return {
        "success": True,
        "data": result,
        "error": None,
    }
