from copy import deepcopy
from datetime import date
from uuid import UUID

from fastapi import APIRouter, BackgroundTasks, Request, Response

from app.api.common import Problem, command, ok
from app.api.shopping import DB, User, commit, owned, replay
from app.models.shopping import Command
from app.services.card_jobs import Snapshot, card_job, current_cards, jobs
from app.services.job_completion import cancel

router = APIRouter(prefix="/api/v1/ai-shopping", tags=["AI shopping"])
PATH = "/requests/{requestId}/event-cards"


@router.post(PATH, status_code=202)
def generate(tasks: BackgroundTasks, requestId: UUID, request: Request, user: User, db: DB):
    key = command(request)
    row = owned(db, requestId, user, True)
    p = row.payload
    if p["status"] != "CONFIRMED":
        raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
    body = {"action": "EVENT_CARDS", "revision": row.revision}
    if prior := replay(db, user, key, requestId, body):
        return ok(prior)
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
    commit(db)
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


@router.get(PATH)
def get_cards(requestId: UUID, request: Request, user: User, db: DB):
    row = owned(db, requestId, user)
    if not row.payload.get("_cardJob") or not (cards := current_cards(db, jobs(request), row)):
        raise Problem(404, "EVENT_CARDS_NOT_READY")
    return ok(
        {
            "utterance": row.payload["utterance"],
            "conditionChips": chips(row.payload["conditions"]),
            "cards": [c.model_dump(mode="json") for c in cards],
        }
    )


def selected_card(db, backend, user: str, request_id: UUID, event_card_id: str):
    """CMB-010 calls this inside its acceptance transaction, before releasing the lock."""
    row = owned(db, request_id, user, True)
    if row.payload["status"] != "CONFIRMED":
        raise Problem(409, "CONDITIONS_NOT_CONFIRMED")
    for card in current_cards(db, backend, row):
        if card.eventCardId == event_card_id:
            return card, row.revision, deepcopy(row.payload["conditions"])
    raise Problem(404, "EVENT_CARD_NOT_FOUND")


@router.delete("/jobs/{jobId}", status_code=204, response_class=Response)
def cancel_job(jobId: UUID, request: Request, user: User, db: DB):
    cancel(db, jobs(request), jobId, user)
    commit(db)
    return Response(status_code=204)
