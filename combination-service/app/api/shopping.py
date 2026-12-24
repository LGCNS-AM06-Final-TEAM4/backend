import asyncio
import logging
from time import time
from typing import Annotated
from uuid import UUID, uuid4

from fastapi import APIRouter, Depends, Request
from fastapi.concurrency import run_in_threadpool
from openai import OpenAIError
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from app.api.common import Problem, command, ok, owner, settings
from app.core.database import get_db
from app.models.shopping import AiCallLog, Command, Shopping
from app.schemas.shopping import Change, Conditions, ShoppingInput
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


def record_call(engine, rid, metrics):
    try:
        with Session(engine) as session:
            session.add(AiCallLog(request_id=rid, **metrics))
            session.commit()
    except Exception:  # noqa: BLE001 - telemetry must never invalidate a shopping request
        logging.getLogger(__name__).warning("ai_call_log write failed for %s", rid)


@router.post("/requests", status_code=201)
async def create(body: ShoppingInput, user: User, cfg: Config, db: DB):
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
            if body.saveHeadcountAsDefault or (
                "saveHeadcountAsDefault" in data
                and (
                    cfg.household_read_url
                    or cfg.household_write_url
                    or p["defaultHeadcount"] is not None
                )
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
