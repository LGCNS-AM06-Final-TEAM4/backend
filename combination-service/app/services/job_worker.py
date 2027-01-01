"""DB polling is the durable queue. Crashes are recovered through expiring claims."""

import asyncio
import logging
import time
from dataclasses import replace
from datetime import UTC, datetime
from uuid import uuid4

from sqlalchemy.exc import SQLAlchemyError

from app.core.tracing import trace
from app.services.combination_calculator import calculate_combination
from app.services.combination_editor import CombinationError
from app.services.combination_models import parse_calculation_input
from app.services.seasoning_names import seasoning_names

log = logging.getLogger(__name__)
EXECUTION_TIMEOUT_SECONDS = 120
# Two tries of 5 seconds. Its own limit, so a slow preference service never uses up the main meal's time.
PREFERENCE_TIMEOUT_SECONDS = 15


def draft_payload(claim, result):
    context = claim.snapshot["eventContext"]
    items = []
    for item in result["items"]:
        roles = {context["lineRoles"][line] for line in item["recipeLineIds"]}
        if len(roles) != 1:
            raise ValueError("ambiguous item role")
        product_id, quantity = item["productId"], item["quantity"]
        if (
            not isinstance(product_id, str)
            or not 1 <= len(product_id) <= 64
            or product_id != product_id.strip()
            or type(quantity) is not int
            or not 1 <= quantity <= 2147483647
        ):
            raise ValueError("EVT-005 item exceeds consumer limits")
        if roles == {"SIDE"}:
            continue
        if roles != {"MAIN"}:
            raise ValueError("invalid item role")
        items.append(
            {
                "productId": item["productId"],
                "skuId": context.get("skuByProductId", {}).get(item["productId"]),
                "quantity": item["quantity"],
                "role": next(iter(roles)),
            }
        )
    if not items:
        raise ValueError("missing MAIN item")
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


async def renew_while_running(repository, claim):
    while True:
        await asyncio.sleep(repository.lease_seconds / 3)
        try:
            if not await asyncio.to_thread(repository.renew, claim):
                return
        except SQLAlchemyError as error:
            log.warning("Generation lease renewal failed: %s", type(error).__name__)


async def read_preference(side_source, claim):
    """Optional as well: without it every ingredient is bought and there are no snacks or drinks."""
    if side_source is None:
        return None
    try:
        async with asyncio.timeout(PREFERENCE_TIMEOUT_SECONDS):
            return await side_source.preference(claim)
    except Exception as error:  # noqa: BLE001 - see docstring
        log.warning("Preferences not used job=%s cause=%s",
                    claim.job_id, getattr(error, "code", type(error).__name__))
        return None


def without_owned(calculation, preference, ingredient_names=None):
    """Leave the seasonings the user has at home out of the shopping list.

    ingredient_names: semanticId -> name in the recipe file, to find other names of the same seasoning.
    """
    if preference is None:
        return calculation
    known = ingredient_names or {}
    names = {name for key in preference.pantry_ids if key in known for name in seasoning_names(known[key])}
    owned = calculation.pantry_semantic_ids | preference.pantry_ids | {
        line.semantic_id for line in calculation.ingredients
        if line.semantic_id in known and known[line.semantic_id] in names
    }
    if all(line.pantry_eligible and line.semantic_id in owned for line in calculation.ingredients):
        return calculation  # A sauce made only of owned seasonings would leave nothing to buy.
    return replace(calculation, pantry_semantic_ids=owned)


async def prepare_sides(side_source, claim, result, deadline, preference):
    """Snacks and drinks are optional: whatever goes wrong here, the finished main meal is saved."""
    if preference is None or result["status"] != "SUCCEEDED" or not result["items"]:
        return None
    try:
        async with asyncio.timeout_at(deadline):
            return await side_source.prepare(claim, result, preference)
    except Exception as error:  # noqa: BLE001 - see docstring
        log.warning("Side recommendations skipped job=%s cause=%s",
                    claim.job_id, getattr(error, "code", type(error).__name__))
        return None


async def run_one(repository, candidates, side_source=None):
    claim = await asyncio.to_thread(repository.claim)
    if claim is None:
        return False
    with trace(claim.snapshot.get("traceId")):  # Jobs accepted before this field get a new one.
        log.info("Generation started job=%s", claim.job_id)
        started = time.monotonic()
        try:
            await _run_claimed(repository, candidates, side_source, claim)
        finally:
            log.info("Generation ended job=%s ms=%d",
                     claim.job_id, (time.monotonic() - started) * 1000)
    return True


async def _run_claimed(repository, candidates, side_source, claim):
    heartbeat = asyncio.create_task(renew_while_running(repository, claim))
    try:
        calculation = parse_calculation_input(claim.snapshot["calculationInput"])
        preference = await read_preference(side_source, claim)
        calculation = without_owned(calculation, preference, getattr(candidates, "ingredient_names", None))
        deadline = asyncio.get_running_loop().time() + EXECUTION_TIMEOUT_SECONDS
        try:
            async with asyncio.timeout_at(deadline):
                result = await calculate_combination(calculation, candidates)
        except TimeoutError:
            await asyncio.to_thread(repository.fail, claim, "COMBINATION_EXECUTION_TIMEOUT")
            return
        sides = await prepare_sides(side_source, claim, result, deadline, preference)
        if result["status"] != "SUCCEEDED":
            code = (result.get("error") or {}).get("code") or "COMBINATION_INCOMPLETE"
            await asyncio.to_thread(repository.fail, claim, code, result)
        elif not result["items"]:
            await asyncio.to_thread(repository.fail, claim, "COMBINATION_EMPTY", result)
        else:
            try:
                payload = draft_payload(claim, result)
            except (KeyError, TypeError, ValueError):
                await asyncio.to_thread(repository.fail, claim, "DRAFT_CONTEXT_INVALID", result)
                return
            if sides is not None:
                try:
                    await asyncio.to_thread(repository.complete, claim, result, payload, sides)
                    return
                except (CombinationError, ValueError) as error:
                    # Rolled back as a whole; the same claim can still save the main meal.
                    log.warning("Side recommendations not saved job=%s cause=%s",
                                claim.job_id, getattr(error, "code", type(error).__name__))
            await asyncio.to_thread(repository.complete, claim, result, payload)
    except CombinationError as error:
        await asyncio.to_thread(repository.fail, claim, error.code)
    except Exception as error:  # noqa: BLE001 - persist unexpected worker failures.
        log.error("Generation execution failed: %s", type(error).__name__)
        # complete() has already rolled back if either result or outbox insertion failed.
        # If even this transaction fails, leave the durable claim for lease recovery.
        await asyncio.to_thread(repository.fail, claim, "COMBINATION_EXECUTION_FAILED")
    finally:
        heartbeat.cancel()
        await asyncio.gather(heartbeat, return_exceptions=True)
