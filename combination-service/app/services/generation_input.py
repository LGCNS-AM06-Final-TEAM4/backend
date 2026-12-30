"""Turn a selected event card and its confirmed conditions into a CMB-010 job snapshot."""

from typing import Protocol
from uuid import UUID

from app.api.common import Problem
from app.api.event_cards import selected_card
from app.models.shopping import Shopping
from app.services.card_jobs import Card, Jobs
from app.services.job_contracts import JobError


class RecipeInputs(Protocol):
    def build(self, card: Card, conditions: dict, mode: str) -> dict | None:
        """Return catalogVersion, recipe, packageSpecs and lineRoles, or None if unavailable.

        quantityPolicy and avoid are optional and are frozen into the job when present.
        """
        ...


class CardSnapshots:
    """SnapshotProvider backed by the event-card run stored for the shopping request."""

    def __init__(self, card_jobs: Jobs, inputs: RecipeInputs):
        self.card_jobs, self.inputs = card_jobs, inputs

    def resolve(self, db, owner_id, request_id, event_card_id):
        try:
            rid = UUID(request_id)
        except ValueError:
            raise JobError(404, "EVENT_CARD_NOT_FOUND") from None
        try:
            # Locks the request row until the caller commits the accepted job.
            card, revision, conditions = selected_card(
                db, self.card_jobs, owner_id, rid, event_card_id
            )
        except Problem as error:
            # Do not reveal whether another user's request exists.
            if error.code in ("FORBIDDEN", "REQUEST_NOT_FOUND"):
                raise JobError(404, "EVENT_CARD_NOT_FOUND") from None
            raise
        row = db.get(Shopping, str(rid))
        mode = row.payload["cookMode"]
        built = self.inputs.build(card, conditions, mode)
        if built is None:
            raise JobError(503, "GENERATION_INPUT_NOT_READY")
        situation = (
            (conditions.get("situationCode") or "").strip() or conditions["situation"].strip()
        )
        return {
            "ownerId": row.owner,
            "requestId": request_id,
            "eventCardId": card.eventCardId,
            "confirmed": row.payload["status"] == "CONFIRMED",
            "conditionRevision": revision,
            "cardConditionRevision": revision,  # selected_card only returns the current revision
            "expiresAt": row.expires,
            "calculationInput": {
                "requestId": request_id,
                "eventCardId": card.eventCardId,
                "catalogVersion": built["catalogVersion"],
                "headcount": conditions["headcount"],
                "recipe": built["recipe"],
                # Preference is not connected yet, so nothing is assumed to be at home.
                "pantrySemanticIds": [],
                "packageSpecs": built["packageSpecs"],
                **{key: built[key] for key in ("quantityPolicy", "avoid") if key in built},
            },
            "eventContext": {
                "recipeNames": built.get("recipeNames") or [card.title.strip()],
                "title": card.title.strip()[:255].strip(),
                "situationKey": situation[:100].strip(),
                "mode": mode,
                "imageUrl": str(card.imageUrl) if card.imageUrl else None,
                "lineRoles": built["lineRoles"],
            },
        }
