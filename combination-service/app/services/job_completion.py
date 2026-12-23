"""One conditional update arbitrates completion and cancellation for both job kinds."""

from collections.abc import Callable
from uuid import UUID

from sqlalchemy.orm import Session

from app.api.common import Problem
from app.services.card_jobs import Jobs


def cancel(db: Session, backend: Jobs, job_id: UUID, owner: str):
    job = backend.read(db, job_id)
    if not job or job.job_id != job_id:
        raise Problem(404, "JOB_NOT_FOUND")
    if job.snapshot.owner != owner:
        raise Problem(403, "FORBIDDEN")
    if job.status != "RUNNING" or not backend.transition(db, job_id, owner, "CANCELED"):
        raise Problem(409, "JOB_ALREADY_FINISHED")


def publish_if_running(
    db: Session, backend: Jobs, job_id: UUID, owner: str, persist: Callable[[Session], None]
) -> bool:
    """#129 worker hook. Caller owns transaction. Persist result and outbox together."""
    if not backend.transition(db, job_id, owner, "SUCCEEDED"):
        return False
    persist(db)
    return True
