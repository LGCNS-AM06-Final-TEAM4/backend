import asyncio
from time import time
from typing import Annotated
from uuid import uuid4

from fastapi import APIRouter, Depends
from fastapi.concurrency import run_in_threadpool
from openai import OpenAIError
from sqlalchemy.exc import IntegrityError

from app.api.common import Problem, ok, owner, settings
from app.core.database import get_db
from app.models.shopping import Shopping
from app.schemas.shopping import Conditions, ShoppingInput
from app.services import household, shopping_extract

User = Annotated[str, Depends(owner)]
Config = Annotated[object, Depends(settings)]
DB = Annotated[object, Depends(get_db)]
router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI shopping"])


def missing(c):
    return [k.upper() for k in ("situation", "headcount") if c[k] is None]


def check_count(count):
    if count is not None and not 1 <= count <= 20:
        raise Problem(400, "HEADCOUNT_OUT_OF_RANGE")


def view(row):
    return {k: v for k, v in row.payload.items() if not k.startswith("_")}


def commit(db):
    try:
        db.commit()
    except IntegrityError:
        db.rollback()
        raise Problem(409, "VERSION_CONFLICT")


@router.post("/requests", status_code=201)
async def create(body: ShoppingInput, user: User, cfg: Config, db: DB):
    rid = str(uuid4())
    failure = None
    try:
        c = await asyncio.wait_for(shopping_extract.extract(body.utterance, cfg), timeout=10)
        check_count(c.headcount)
    except (TimeoutError, OpenAIError, ValueError, IndexError) as exc:
        failure = (
            Problem(504, "AI_TIMEOUT", requestId=rid)
            if isinstance(exc, TimeoutError)
            else Problem(502, "AI_RESPONSE_FAILED", requestId=rid)
        )
        c = Conditions()
    default, version = await run_in_threadpool(household.defaults, cfg, user)
    data = c.model_dump(mode="json")
    payload = dict(
        requestId=rid,
        utterance=body.utterance,
        cookMode=body.cookMode,
        conditions=data,
        mentionedFields=list(c.model_dump(exclude_defaults=True, exclude={"situationCode"})),
        missingFields=missing(data),
        defaultHeadcount=default,
        status="FAILED" if failure else "EXTRACTED",
        _version=version,
    )
    row = Shopping(id=rid, owner=user, payload=payload, expires=time() + 86400)
    result = view(row)
    db.add(row)
    await run_in_threadpool(commit, db)
    if failure:
        raise failure
    return ok(result)
