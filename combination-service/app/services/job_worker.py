"""DB polling is the durable queue. Crashes are recovered through expiring claims."""

import asyncio
import logging
from datetime import UTC, datetime
from uuid import uuid4

from app.services.combination_calculator import calculate_combination
from app.services.combination_models import parse_calculation_input

log = logging.getLogger(__name__)


def draft_payload(claim, result):
    context = claim.snapshot["eventContext"]
    items = []
    for item in result["items"]:
        roles = {context["lineRoles"][line] for line in item["recipeLineIds"]}
        if len(roles) != 1:
            raise ValueError("ambiguous item role")
        if len(item["productId"]) > 64 or not 1 <= item["quantity"] <= 2147483647:
            raise ValueError("EVT-005 item exceeds consumer limits")
        items.append(
            {
                "productId": item["productId"],
                "skuId": context.get("skuByProductId", {}).get(item["productId"]),
                "quantity": item["quantity"],
                "role": next(iter(roles)),
            }
        )
    return {
        "eventId": str(uuid4()),
        "userId": claim.owner_id,
        "combinationId": str(uuid4()),
        "action": "DRAFT",
        "version": 1,
        "situationKey": context["situationKey"],
        "mode": context["mode"],
        "servings": result["headcount"],
        "title": context["title"],
        "imageUrl": context.get("imageUrl"),
        "items": items,
        "occurredAt": datetime.now(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
    }


async def run_one(repository, candidates):
    claim = await asyncio.to_thread(repository.claim)
    if claim is None:
        return False
    try:
        calculation = parse_calculation_input(claim.snapshot["calculationInput"])
        result = await calculate_combination(calculation, candidates)
        if result["status"] != "SUCCEEDED":
            code = (result.get("error") or {}).get("code") or "COMBINATION_INCOMPLETE"
            await asyncio.to_thread(repository.fail, claim, code, result)
        elif not result["items"]:
            await asyncio.to_thread(repository.fail, claim, "COMBINATION_EMPTY", result)
        else:
            try:
                payload = draft_payload(claim, result)
            except (KeyError, ValueError):
                await asyncio.to_thread(repository.fail, claim, "DRAFT_CONTEXT_INVALID", result)
                return True
            await asyncio.to_thread(repository.complete, claim, result, payload)
    except Exception:
        log.exception("Generation execution failed: job_id=%s", claim.job_id)
        # complete() has already rolled back if either result or outbox insertion failed.
        # If even this transaction fails, leave the durable claim for lease recovery.
        await asyncio.to_thread(repository.fail, claim, "COMBINATION_EXECUTION_FAILED")
    return True
