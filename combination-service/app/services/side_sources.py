"""Catalog-backed side pool, joined with the PREF-I01 recommendation release.

The immutable release is cached by version in the worker. Display facts and prices are
always refreshed through CAT-I01. No service's database is accessed here.
"""

import asyncio
import logging
from dataclasses import dataclass

import httpx
from pydantic import ValidationError

from app.core.metrics import record_ai_fallback
from app.schemas.combination_detail import CurrentProduct
from app.schemas.combination_generation import RecommendationProfile, SideCandidate
from app.services.combination_editor import CombinationError
from app.services.edit_catalog import _send_with_retry
from app.services.preference_context import load_context
from app.services.side_recommendations import explain_sides, local_reasons, select_sides

# People do not choose a snack by its size, pack count or storage, so these are not tastes.
PACKAGE_KINDS = {"volume", "count", "storage"}
BATCH = 200  # CAT-I01 limit

log = logging.getLogger(__name__)


def envelope(response):
    response.raise_for_status()
    body = response.json()
    if body.get("success") is not True or body.get("error") is not None:
        raise ValueError("invalid catalog envelope")
    return body["data"]


@dataclass
class PreparedSides:
    selected: list
    reasons: list
    generation: object


class SideSource:
    def __init__(self, settings, record_call=None):
        self.settings = settings
        self.record_call = record_call  # stores the usage of one live AI call
        self.version = None
        self.rows = []
        self.package_ids = None

    @staticmethod
    async def batch(client, headers, rows):
        """Current facts of up to BATCH products, each accounted for exactly once."""
        ids = [row["productId"] for row in rows]
        data = envelope(await _send_with_retry(client, "POST", "/internal/v1/products/batch", headers,
                                               json={"productIds": ids}))
        found = [row["productId"] for row in data["items"]] + data["notFoundIds"]
        if len(found) != len(set(found)) or set(found) != set(ids):
            raise ValueError("invalid catalog batch coverage")
        return data["items"]

    async def find_package_ids(self, client, headers, rows):
        """Attribute IDs that mean a size, count or storage; the release lists IDs without a kind.

        Asked once per release, with only the products needed to see every attribute. A product may
        be gone by now, so its attributes are asked again through others; one never seen is ignored.
        """
        wanted, kinds, rest = {key for row in rows for key in row["attributeIds"]}, {}, list(rows)
        while True:
            missing, sample, later = wanted - kinds.keys(), [], []
            for row in rest:
                new = missing.intersection(row["attributeIds"])
                (sample if new else later).append(row)
                missing -= new
            if not sample:
                return {key for key in wanted if kinds.get(key) in PACKAGE_KINDS or key not in kinds}
            for start in range(0, len(sample), BATCH):
                for row in await self.batch(client, headers, sample[start:start + BATCH]):
                    kinds.update({a["attributeId"]: a["kind"] for a in row["attributes"]})
            rest = later

    async def pool(self, client, preference):
        version = preference.versions.catalogVersion
        dictionary = preference.versions.dictionaryVersion
        headers = {"X-Internal-Key": self.settings.internal_key}
        if self.version != (version, dictionary):
            rows, cursors, cursor = [], set(), None
            for _ in range(100):  # bounded traversal; never use a truncated release
                data = envelope(await _send_with_retry(
                    client, "GET", "/internal/v2/catalog/recommendation-snapshot", headers,
                    params={"cursor": cursor} if cursor else {"size": 500},
                ))
                if (data["status"] != "AVAILABLE" or data["catalogVersion"] != version
                        or data["manifest"]["dictionaryVersion"] != dictionary):
                    raise ValueError("catalog release mismatch")
                rows.extend(data["items"])
                cursor = data["nextCursor"]
                if cursor is None:
                    break
                if not isinstance(cursor, str) or not cursor or cursor in cursors:
                    raise ValueError("invalid catalog cursor")
                cursors.add(cursor)
            else:
                raise ValueError("catalog traversal limit")
            ids = [row["productId"] for row in rows]
            if len(ids) != len(set(ids)):
                raise ValueError("duplicate catalog product")
            self.version, self.rows, self.package_ids = (version, dictionary), rows, None

        wishes = {w.productId for w in preference.wishlist.items}
        weights = {w.attributeId: float(w.weight) for w in preference.generalPreference.attributeWeights}
        eligible = [row for row in self.rows if (
            row["departmentId"] in {"03-간식", "18-생수_음료"}
            and row["recommendable"] is True and row["saleStatus"] == "ON_SALE"
            and row["safetyInfoStatus"] == row["ingredientInfoStatus"] == "COMPLETE"
        )]
        if len(eligible) > BATCH:
            if self.package_ids is None:
                self.package_ids = await self.find_package_ids(client, headers, eligible)
            weights = {key: value for key, value in weights.items() if key not in self.package_ids}
        # Bound CAT-I01 to its 200-ID contract while retaining strongest known matches first.
        eligible.sort(key=lambda row: (
            row["productId"] not in wishes,
            -sum(weights.get(key, 0) for key in row["attributeIds"])
            if preference.personalization.personalizationUnlocked else 0,
            row["productId"],
        ))
        eligible = eligible[:BATCH]
        if not eligible:
            return []
        by_id = {row["productId"]: row for row in eligible}
        candidates = []
        for row in await self.batch(client, headers, eligible):
            frozen = by_id[row["productId"]]
            if (row["dictionaryVersion"] != dictionary
                    or row["sourceRevision"] != frozen["productVersion"]
                    or row["saleStatus"] != "ON_SALE" or row["soldOut"] is not False):
                continue
            category = row["categoryPath"]
            if not category:
                continue
            labels = {a["attributeId"]: a["value"] for a in row["attributes"]
                      if a["attributeId"] in frozen["attributeIds"] and a["value"]
                      and a["kind"] not in PACKAGE_KINDS}
            candidates.append(SideCandidate(
                product=CurrentProduct(
                    productId=row["productId"], skuId=None, name=row["name"],
                    imageUrl=next(iter(row["imageUrls"]), None), price=row["price"],
                    discountPrice=row["discountPrice"], saleStatus=row["saleStatus"],
                    soldOut=row["soldOut"], warnings=[], allergyChecked=True,
                    categoryId=row["categoryId"],
                ),
                kind="SNACK" if frozen["departmentId"] == "03-간식" else "DRINK",
                department=frozen["departmentId"], categoryLeaf=category[-1],
                categoryId=row["categoryId"], quantity=1, attributeLabels=labels,
                ingredientIds=frozen["ingredientIds"],
                ingredientNames=[i["name"] for i in row["ingredients"]],
                allergenCodes=frozen["allergenIds"],
                catalogVersion=version, dictionaryVersion=dictionary,
                safetyMetadataVersion=frozen["safetyMetadataVersion"],
            ))
        return candidates

    async def preference(self, claim):
        """The user's current preferences, or None when no preference service is configured."""
        return await load_context(self.settings, claim.owner_id)

    async def prepare(self, claim, calculation, preference):
        from app.schemas.combination_detail import RecommendationGeneration
        from app.services.side_recommendations import PROMPT_VERSION

        try:
            async with httpx.AsyncClient(base_url=self.settings.catalog_service_url,
                                         timeout=10, trust_env=False) as client:
                pool = await self.pool(client, preference)
        except (httpx.HTTPError, ValueError, TypeError, KeyError, ValidationError):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        event = claim.snapshot["eventContext"]
        avoid = claim.snapshot["calculationInput"].get("avoid", {})
        profile = RecommendationProfile(
            situation=event["situationKey"], recipeNames=event.get("recipeNames") or [event["title"]],
            allergyCodes=avoid.get("allergenCodes", []), exclusions=avoid.get("terms", []),
            excludedFoodCodes=avoid.get("nameCodes", []),
        )
        # An optional side shortage must not turn a valid main meal into a failed job.
        selected = select_sides(pool, profile, {row["productId"] for row in calculation["items"]},
                                preference, require_counts=False)
        provider, metrics = "OPENAI" if self.settings.llm_mode == "live" else "MOCK", {}
        try:
            reasons = await explain_sides(selected, profile, self.settings, metrics)
        except CombinationError as error:
            # The products are already checked, so only the model's wording is missing.
            log.warning("Using local side reasons job=%s cause=%s", claim.job_id, error.code)
            record_ai_fallback("side_reasons", error.code.lower())
            provider, reasons = "MOCK", local_reasons(selected, profile)
        finally:
            if metrics and self.record_call is not None:
                await asyncio.to_thread(self.record_call, metrics)
        generation = RecommendationGeneration(
            provider=provider,
            model=self.settings.resolved_recommendation_model, promptVersion=PROMPT_VERSION,
            preferenceEpoch=preference.versions.preferenceEpoch,
            preferenceRevision=preference.versions.authorityRevision,
            catalogVersion=preference.versions.catalogVersion,
            dictionaryVersion=preference.versions.dictionaryVersion,
        ) if reasons else None
        return PreparedSides(selected, reasons, generation)
