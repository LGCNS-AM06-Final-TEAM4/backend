"""Short transactions with DB uniqueness, row claims and fencing tokens (PostgreSQL)."""

import logging
import time
from datetime import datetime
from uuid import UUID, uuid4

from sqlalchemy import or_, select
from sqlalchemy.exc import IntegrityError

from app.api.common import Problem
from app.core.tracing import current_trace_id
from app.models.combination import Combination, CombinationOutbox
from app.models.generation_job import CalculatedCombination, GenerationJob
from app.models.shopping import AiCallLog
from app.schemas.combination_detail import (
    CurrentProduct,
    DetailContext,
    ItemAssignment,
)
from app.services.card_jobs import Jobs
from app.services.combination_editor import slider_context
from app.services.combination_generation import compose_sides
from app.services.job_contracts import JobClaim, JobError
from app.services.withdrawal_guard import (
    ensure_user_not_withdrawn,
    is_user_withdrawn,
    user_withdrawal_lock,
)


def public_job(job):
    return {
        "jobId": job.id,
        "type": job.kind,
        "status": job.status,
        "stage": job.stage,
        "requestId": job.request_id,
        "eventCardId": job.event_card_id,
        "resultId": job.result_id,
        "errorCode": job.error_code,
    }


class JobRepository:
    def __init__(self, sessions, *, clock=time.time, lease_seconds=60, max_attempts=3):
        self.sessions, self.clock = sessions, clock
        self.lease_seconds, self.max_attempts = lease_seconds, max_attempts

    def record_ai_call(self, metrics):
        """Usage and cost only, in its own transaction. It must never fail a combination."""
        try:
            with self.sessions.begin() as db:
                db.add(AiCallLog(request_id=str(uuid4()), **metrics))
        except Exception as error:  # noqa: BLE001 - telemetry
            logging.getLogger(__name__).warning("ai_call_log write failed: %s", type(error).__name__)

    def existing(self, owner_id, key, body):
        with self.sessions() as db:
            ensure_user_not_withdrawn(
                db, owner_id, error_factory=lambda: JobError(401, "UNAUTHORIZED")
            )
            job = db.scalar(
                select(GenerationJob).where(
                    GenerationJob.owner_id == owner_id,
                    GenerationJob.kind == "COMBINATION",
                    GenerationJob.command_key == key,
                )
            )
            if job is None:
                return None
            if job.body != body:
                raise JobError(422, "COMMAND_PAYLOAD_MISMATCH")
            return public_job(job)

    def accept(self, owner_id, key, body, snapshot):
        return self.accept_from(owner_id, key, body, lambda db: snapshot)

    def accept_from(self, owner_id, key, body, resolve):
        """Resolve the card snapshot and insert the job in one transaction."""
        try:
            with self.sessions.begin() as db, user_withdrawal_lock(db, owner_id):
                ensure_user_not_withdrawn(
                    db,
                    owner_id,
                    error_factory=lambda: JobError(401, "UNAUTHORIZED"),
                    rollback_on_block=False,
                )
                # The worker goes on with the trace of this request.
                snapshot = {**resolve(db), "traceId": current_trace_id()}
                job = GenerationJob(
                    id=str(uuid4()),
                    owner_id=owner_id,
                    kind="COMBINATION",
                    command_key=key,
                    body=body,
                    request_id=body["requestId"],
                    event_card_id=body["eventCardId"],
                    condition_revision=snapshot["conditionRevision"],
                    snapshot=snapshot,
                    status="RUNNING",
                    stage="UNDERSTANDING",
                    attempts=0,
                    created_at=self.clock(),
                )
                db.add(job)
                db.flush()
                result = public_job(job)
            return result
        except (IntegrityError, JobError, Problem):
            # The unique command key is arbitrated by the DB, including concurrent accepts.
            # A concurrent replay may also find the card gone after the first accept committed.
            existing = self.existing(owner_id, key, body)
            if existing is None:
                raise
            return existing

    def status(self, owner_id, job_id, card_jobs: Jobs | None = None):
        try:
            card_job_id = UUID(job_id) if card_jobs is not None else None
        except ValueError:
            card_job_id = None
        with self.sessions() as db:
            ensure_user_not_withdrawn(
                db, owner_id, error_factory=lambda: JobError(401, "UNAUTHORIZED")
            )
            job = db.get(GenerationJob, job_id)
            if job is not None and job.owner_id == owner_id:
                return public_job(job)
            if card_jobs is not None and card_job_id is not None:
                card_run = card_jobs.read(db, card_job_id)
                if (
                    card_run is not None
                    and card_run.kind == "EVENT_CARDS"
                    and card_run.snapshot.owner == owner_id
                ):
                    return {
                        "jobId": str(card_run.job_id),
                        "type": card_run.kind,
                        "status": card_run.status,
                        "stage": "SETTING_CARDS",
                        "requestId": card_run.snapshot.request_id,
                        "eventCardId": None,
                        "resultId": None,
                        "errorCode": (
                            "EVENT_CARD_GENERATION_FAILED" if card_run.status == "FAILED" else None
                        ),
                    }
        raise JobError(404, "JOB_NOT_FOUND")

    def cancel(self, owner_id, job_id):
        """Cancel a RUNNING combination job. False means it is not this owner's combination job."""
        with self.sessions.begin() as db, user_withdrawal_lock(db, owner_id):
            ensure_user_not_withdrawn(
                db,
                owner_id,
                error_factory=lambda: JobError(401, "UNAUTHORIZED"),
                rollback_on_block=False,
            )
            # Same row lock as claim/complete/fail: whoever commits first decides the outcome.
            job = db.scalar(
                select(GenerationJob)
                .where(
                    GenerationJob.id == job_id,
                    GenerationJob.owner_id == owner_id,
                    GenerationJob.kind == "COMBINATION",
                )
                .with_for_update()
            )
            if job is None:
                return False
            if job.status != "RUNNING":
                raise JobError(409, "JOB_ALREADY_FINISHED")
            job.status, job.token, job.lease_until = "CANCELED", None, None
            return True

    def claim(self):
        now = self.clock()
        with self.sessions.begin() as db:
            while True:
                job = db.scalar(
                    select(GenerationJob)
                    .where(
                        GenerationJob.kind == "COMBINATION",
                        GenerationJob.status == "RUNNING",
                        or_(GenerationJob.token.is_(None), GenerationJob.lease_until <= now),
                    )
                    .order_by(GenerationJob.created_at, GenerationJob.id)
                    .with_for_update(skip_locked=True)
                    .limit(1)
                )
                if job is None:
                    return None
                if is_user_withdrawn(db, job.owner_id):
                    job.status, job.token, job.lease_until = "CANCELED", None, None
                    db.flush()
                    continue
                if job.attempts >= self.max_attempts:
                    job.status, job.error_code = "FAILED", "EXECUTION_RETRY_EXHAUSTED"
                    job.token, job.lease_until = None, None
                    db.flush()
                    continue
                job.token, job.lease_until = str(uuid4()), now + self.lease_seconds
                job.attempts += 1
                job.stage = "PICKING_PRODUCTS"
                return JobClaim(job.id, job.token, job.owner_id, job.snapshot)

    def _locked(self, db, claim):
        job = db.scalar(
            select(GenerationJob).where(GenerationJob.id == claim.job_id).with_for_update()
        )
        if (
            job is None
            or job.status != "RUNNING"
            or job.token != claim.token
            or job.lease_until <= self.clock()
        ):
            return None
        return job

    def renew(self, claim):
        with self.sessions.begin() as db, user_withdrawal_lock(db, claim.owner_id):
            if is_user_withdrawn(db, claim.owner_id):
                return False
            job = self._locked(db, claim)
            if job is None:
                return False
            job.lease_until = self.clock() + self.lease_seconds
            return True

    def fail(self, claim, code, diagnostics=None):
        with self.sessions.begin() as db, user_withdrawal_lock(db, claim.owner_id):
            if is_user_withdrawn(db, claim.owner_id):
                return False
            job = self._locked(db, claim)
            if job is None:
                return False
            job.status, job.error_code, job.diagnostics = "FAILED", code, diagnostics
            job.token, job.lease_until = None, None
            return True

    def complete(self, claim, calculation, payload, sides=None):
        # Result, DRAFT intent and success are a single commit, never a broker call here.
        with self.sessions.begin() as db, user_withdrawal_lock(db, claim.owner_id):
            if is_user_withdrawn(db, claim.owner_id):
                return False
            job = self._locked(db, claim)
            if job is None:
                return False
            result = CalculatedCombination(
                id=payload["combinationId"],
                job_id=job.id,
                owner_id=job.owner_id,
                version=1,
                calculation=calculation,
                created_at=self.clock(),
            )
            db.add(result)
            db.flush()
            context = claim.snapshot["eventContext"]
            roles = context["lineRoles"]
            pantry_label_map = {
                line["lineId"]: line["name"].strip()
                for line in claim.snapshot["calculationInput"]["recipe"]["ingredients"]
            }
            pantry_labels = {
                line["lineId"]: pantry_label_map[line["lineId"]]
                for line in calculation.get("pantryExcludedIngredients", [])
                if isinstance(line, dict) and isinstance(line.get("lineId"), str)
            }
            item_assignments = []
            for index, item in enumerate(calculation["items"]):
                item_id = f"item-{index + 1}-{item['productId']}"
                line_roles = [
                    roles[line_id]
                    for line_id in item["recipeLineIds"]
                    if line_id in roles
                ]
                if not line_roles or len(set(line_roles)) != 1:
                    raise ValueError("ambiguous item role")
                role = line_roles[0]
                item_assignments.append(ItemAssignment(
                    itemId=item_id,
                    productId=item["productId"],
                    skuId=context.get("skuByProductId", {}).get(item["productId"]),
                    role=role,
                    excluded=role != "MAIN",
                ))
            detail_context = DetailContext(
                combinationId=payload["combinationId"],
                title=context["title"],
                imageUrl=context.get("imageUrl"),
                saved=False,
                version=1,
                draftSavedAt=payload["occurredAt"],
                sliderLevel=0,
                sliderLevels=[],
                items=item_assignments,
                pantryLabels=pantry_labels,
                situationKey=context["situationKey"],
                mode=context["mode"],
                servings=calculation["headcount"],
            )
            reviews = [{
                "productId": item["productId"],
                "skuId": context.get("skuByProductId", {}).get(item["productId"]),
                "warnings": [], "allergyNames": [], "allergyChecked": False,
                "name": item["productId"], "imageUrl": None,
                "price": item["unitPrice"], "discountPrice": item["unitPrice"],
                "saleStatus": "ON_SALE", "soldOut": False,
            } for item in calculation["items"]]
            if sides is not None:
                calculation, detail_context, products = compose_sides(
                    calculation, detail_context, [CurrentProduct.model_validate(r) for r in reviews],
                    sides.selected, sides.reasons, sides.generation,
                )
                reviews = [p.model_dump(mode="json") for p in products]
                result.calculation = calculation
            detail_context = slider_context(detail_context)
            db.add(Combination(
                id=detail_context.combinationId,
                owner=job.owner_id,
                version=1,
                calculation=calculation,
                context=detail_context.model_dump(mode="json"),
                product_reviews=reviews,
            ))
            db.flush()
            occurred_at = datetime.fromisoformat(payload["occurredAt"])
            db.add(
                CombinationOutbox(
                    event_id=payload["eventId"],
                    event_type="CombinationSaveRequested",
                    aggregate_type="Combination",
                    aggregate_id=result.id,
                    aggregate_revision=1,
                    schema_version="1",
                    payload=payload,
                    occurred_at=occurred_at,
                    published_at=None,
                    attempt_count=0,
                )
            )
            db.flush()
            job.result_id, job.status, job.stage = result.id, "SUCCEEDED", "SETTING_CARDS"
            job.token, job.lease_until = None, None
            return True
