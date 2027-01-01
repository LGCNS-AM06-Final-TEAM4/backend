"""Remove what a user said once the shopping request has expired."""

import asyncio
import logging
from time import time

from sqlalchemy import delete, exists, or_, select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import sessionmaker
from starlette.concurrency import run_in_threadpool

from app.core.config import Settings
from app.core.database import create_db_engine
from app.models.combination import Combination
from app.models.generation_job import GenerationJob
from app.models.shopping import Command, CommandClaim, Shopping
from app.services.event_runtime import CardRun
from app.services.withdrawal_guard import user_withdrawal_lock

log = logging.getLogger(__name__)
GRACE_SECONDS = 3600  # Cards and images asked for just before the expiry may still be in progress.
BATCH_SIZE = 100
STATEMENT_TIMEOUT_MS = 10_000

# Editing a combination reads the allergens and exclusions of its request, with no time limit.
CONDITIONS_IN_USE = or_(
    exists().where(
        Combination.owner == Shopping.owner,
        Combination.calculation["requestId"].as_string() == Shopping.id,
    ),
    exists().where(
        GenerationJob.owner_id == Shopping.owner,
        GenerationJob.request_id == Shopping.id,
        GenerationJob.status == "RUNNING",
    ),
)
HAS_UTTERANCE = Shopping.payload["utterance"].as_string() != ""


def clean_request(sessions: sessionmaker, request_id: str, owner: str, cutoff: float) -> str | None:
    """Delete one expired request, or only its utterance while a combination needs the rest."""
    # The user lock comes before any row lock; see acquire_user_withdrawal_lock.
    with sessions.begin() as db, user_withdrawal_lock(db, owner):
        found = db.execute(
            select(Shopping, CONDITIONS_IN_USE)
            .where(Shopping.id == request_id, Shopping.expires <= cutoff)
            .with_for_update(of=Shopping, skip_locked=True)
        ).one_or_none()
        if found is None:
            return None
        row, in_use = found
        # These hold copies of the utterance and are only read through a request that is not expired.
        for model in (CardRun, CommandClaim, Command):
            db.execute(delete(model).where(model.request_id == request_id))
        if in_use:
            row.payload = {**row.payload, "utterance": ""}
            return "cleared"
        db.delete(row)
        return "deleted"


def clean_batch(sessions: sessionmaker, cutoff: float, after: str, counts: dict) -> str | None:
    """Clean the next requests in id order. Returns the last id, or None when none are left."""
    with sessions() as db:
        found = db.execute(
            select(Shopping.id, Shopping.owner)
            .where(
                Shopping.id > after,
                Shopping.expires <= cutoff,
                or_(HAS_UTTERANCE, ~CONDITIONS_IN_USE),
            )
            .order_by(Shopping.id)
            .limit(BATCH_SIZE)
        ).all()
    for request_id, owner in found:
        try:
            result = clean_request(sessions, request_id, owner, cutoff)
        except SQLAlchemyError as error:
            # One bad or busy request must not keep the others. The next run tries it again.
            log.warning("Utterance cleanup skipped a request: %s", type(error).__name__)
            result = None
        counts[result or "skipped"] += 1
    return found[-1].id if found else None


async def clean_expired(sessions: sessionmaker) -> dict:
    counts = {"deleted": 0, "cleared": 0, "skipped": 0}
    cutoff, after = time() - GRACE_SECONDS, ""
    while after is not None:
        after = await run_in_threadpool(clean_batch, sessions, cutoff, after, counts)
    return counts


async def run_utterance_cleanup(settings: Settings) -> None:
    """Clean at startup and then at every interval. Several instances may run it together."""
    engine = create_db_engine(settings, statement_timeout_ms=STATEMENT_TIMEOUT_MS)
    sessions = sessionmaker(engine)
    try:
        while True:
            try:
                counts = await clean_expired(sessions)
                if any(counts.values()):
                    log.info("Utterance cleanup finished: %s", counts)
            except (SQLAlchemyError, OSError) as error:
                log.warning("Utterance cleanup deferred: %s", type(error).__name__)
            await run_in_threadpool(engine.dispose)  # Hold no connection until the next run.
            await asyncio.sleep(settings.utterance_cleanup_interval_seconds)
    finally:
        await run_in_threadpool(engine.dispose)
