"""Trusted server-side card/confirmed-condition boundary; never supplied by the client."""

import json
from dataclasses import dataclass
from typing import Protocol

from sqlalchemy.orm import Session

from app.services.combination_models import parse_calculation_input


class JobError(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code


class SnapshotProvider(Protocol):
    def resolve(self, db: Session, owner_id: str, request_id: str, event_card_id: str) -> dict:
        """Read with the acceptance session so locks are held until the job is committed."""
        ...


class UnavailableSnapshots:
    def resolve(self, db, owner_id, request_id, event_card_id):
        raise JobError(503, "GENERATION_INPUT_NOT_READY")


def validate_snapshot(snapshot, owner_id, body, now):
    """Assert ownership/linkage/confirmation once, then freeze JSON in the accept transaction."""
    if not isinstance(snapshot, dict):
        raise JobError(503, "GENERATION_INPUT_INVALID")
    if snapshot.get("ownerId") != owner_id:
        raise JobError(404, "EVENT_CARD_NOT_FOUND")
    if (
        snapshot.get("requestId") != body["requestId"]
        or snapshot.get("eventCardId") != body["eventCardId"]
    ):
        raise JobError(404, "EVENT_CARD_NOT_FOUND")
    revision = snapshot.get("conditionRevision")
    if (
        snapshot.get("confirmed") is not True
        or type(revision) is not int
        or revision < 1
        or type(snapshot.get("cardConditionRevision")) is not int
        or snapshot.get("cardConditionRevision") != revision
    ):
        raise JobError(409, "CONDITIONS_NOT_CONFIRMED")
    expires = snapshot.get("expiresAt")
    if type(expires) not in (int, float) or not now < expires < float("inf"):
        raise JobError(404, "EVENT_CARD_NOT_FOUND")
    try:
        frozen = json.loads(json.dumps(snapshot, allow_nan=False))
        calculation = parse_calculation_input(frozen["calculationInput"])
        if (
            calculation.request_id != body["requestId"]
            or calculation.event_card_id != body["eventCardId"]
        ):
            raise ValueError("calculation linkage")
        event = frozen["eventContext"]
        for key, limit in (("title", 255), ("situationKey", 100)):
            value = event[key]
            if (
                not isinstance(value, str) or not value.strip()
                or value != value.strip() or len(value) > limit
            ):
                raise ValueError(key)
        if event["mode"] not in ("COOK", "PREPARED"):
            raise ValueError("mode")
        roles = event["lineRoles"]
        if not isinstance(roles, dict) or any(
            roles.get(line.line_id) not in ("MAIN", "SIDE") for line in calculation.ingredients
        ):
            raise ValueError("lineRoles")
        if event.get("imageUrl") is not None and not isinstance(event["imageUrl"], str):
            raise ValueError("imageUrl")
        skus = event.get("skuByProductId", {})
        if not isinstance(skus, dict) or any(
            not isinstance(k, str)
            or not k
            or k != k.strip()
            or (v is not None and (
                not isinstance(v, str)
                or not v.strip()
                or v != v.strip()
                or len(v) > 64
            ))
            for k, v in skus.items()
        ):
            raise ValueError("skuByProductId")
    except (KeyError, TypeError, ValueError, OverflowError):
        raise JobError(503, "GENERATION_INPUT_INVALID") from None
    return frozen


@dataclass(frozen=True)
class JobClaim:
    job_id: str
    token: str
    owner_id: str
    snapshot: dict
