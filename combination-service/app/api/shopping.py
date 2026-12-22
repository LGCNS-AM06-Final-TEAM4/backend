import asyncio
from typing import Annotated
from time import time
from uuid import UUID, uuid4

from fastapi import APIRouter, Depends, Request
from fastapi.concurrency import run_in_threadpool
from sqlalchemy import select
from sqlalchemy.exc import IntegrityError
from openai import OpenAIError

from app.api.common import Problem, ok, owner, command, settings
from app.core.database import get_db
from app.models.shopping import Shopping, Command
from app.schemas.shopping import ShoppingInput, Change, Conditions
from app.services import household, shopping_extract

User = Annotated[str, Depends(owner)]
DB = Annotated[object, Depends(get_db)]
Config = Annotated[object, Depends(settings)]
router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI shopping"])


def missing(c):
    return [k.upper() for k in ("situation", "headcount") if c[k] is None]


def check_count(count):
    if count is not None and not 1 <= count <= 20:
        raise Problem(400, "HEADCOUNT_OUT_OF_RANGE")


def owned(db, rid, user, lock=False):
    row = db.get(Shopping, str(rid), with_for_update=lock)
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
    prev = db.get(Command, (user, key))
    if prev and (prev.request_id != str(rid) or prev.body != body):
        raise Problem(422, "COMMAND_PAYLOAD_MISMATCH")
    return prev.response if prev else None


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


@router.get("/requests/{requestId}")
def get_request(requestId: UUID, user: User, db: DB):
    return ok(view(owned(db, requestId, user)))


@router.patch("/requests/{requestId}/conditions")
def patch(requestId: UUID, body: Change, request: Request, user: User, db: DB, cfg: Config):
    row = owned(db, requestId, user, True)
    data = body.model_dump(mode="json", exclude_unset=True)
    key = command(request) if request.headers.getlist("Idempotency-Key") else None
    if prior := replay(db, user, key, requestId, data):
        return ok(prior)
    p = row.payload.copy()
    if p["status"] == "FAILED":
        raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
    if not data or ("headcount" in data and body.headcount is None):
        raise Problem(400, "VALIDATION_ERROR")
    check_count(body.headcount)
    fields = body.model_fields_set - {"confirm", "saveHeadcountAsDefault"}
    changes = body.model_dump(mode="json", include=fields)
    c = {**p["conditions"], **changes}
    if "headcount" in changes and c["headcount"] != p["conditions"]["headcount"]:
        row.dirty_count = True
    if body.confirm:
        if not c["situation"]:
            raise Problem(409, "SITUATION_MISSING")
        if c["headcount"] is None:
            raise Problem(400, "VALIDATION_ERROR")
        if row.dirty_count or "saveHeadcountAsDefault" in data or "headcount" in data:
            key = command(request)
            if "saveHeadcountAsDefault" in data or (
                row.dirty_count and (cfg.household_read_url or p["defaultHeadcount"] is not None)
            ):
                count = c["headcount"] if body.saveHeadcountAsDefault else None
                try:
                    p["_version"] = household.update_default(cfg, user, key, count, p["_version"])
                except Problem as exc:
                    if exc.status == 409:
                        p["defaultHeadcount"], p["_version"] = household.defaults(cfg, user)
                        row.payload = p
                        commit(db)
                    raise
                p["defaultHeadcount"] = count
            row.dirty_count = False
    p.update(
        conditions=c, missingFields=missing(c), status="CONFIRMED" if body.confirm else "EXTRACTED"
    )
    row.payload = p
    row.revision += 1
    result = view(row)
    if key:
        db.add(Command(owner=user, key=key, request_id=row.id, body=data, response=result))
    commit(db)
    return ok(result)
