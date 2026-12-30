"""Read-only API-PREF-I01 adapter. IDs are joined exactly, never guessed from labels.

Only the fields used by the pantry and by side recommendations are projected. The producer owns the rest
of the context contract; raw history, onboarding and safety data never enter an LLM prompt.
"""

from decimal import Decimal
from typing import Annotated, Literal
from urllib.parse import quote

import httpx
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator, model_validator

from app.services.combination_editor import CombinationError

Id = Annotated[str, Field(strict=True, min_length=1, max_length=128)]
Number = Annotated[str, Field(strict=True, pattern=r"^(0|[1-9][0-9]*)$")]


class Projection(BaseModel):
    model_config = ConfigDict(extra="ignore", strict=True)


class Versions(Projection):
    preferenceEpoch: Number
    authorityRevision: Number
    catalogVersion: Id
    dictionaryVersion: Id


class Personalization(Projection):
    confirmedLikeCount: Number
    personalizationUnlocked: bool
    unlockThreshold: Literal["10"]


class Weight(Projection):
    attributeId: Id
    weight: str

    @field_validator("weight")
    @classmethod
    def finite_weight(cls, value):
        try:
            number = Decimal(value)
        except ArithmeticError:
            raise ValueError("invalid weight") from None
        if not number.is_finite() or not -1 <= number <= 1:
            raise ValueError("invalid weight")
        return value


class General(Projection):
    status: Literal["EMPTY", "HAS_ACTIVITY"]
    aggregationVersion: Literal[2]
    numericPolicy: Literal["binary64-num03-v1"]
    attributeWeights: list[Weight]

    @model_validator(mode="after")
    def unique_weights(self):
        ids = [row.attributeId for row in self.attributeWeights]
        if len(ids) != len(set(ids)) or self.status == "EMPTY" and ids:
            raise ValueError("invalid weights")
        return self


class Allergen(Projection):
    allergenId: Id
    dictionaryVersion: Id


class Exclusion(Projection):
    targetKind: Literal["PRODUCT", "INGREDIENT"]
    targetId: Id
    dictionaryVersion: Id | None


class Safety(Projection):
    status: Literal["READY"]
    allergens: list[Allergen]
    confirmedExclusions: list[Exclusion]
    pendingExclusions: list[Exclusion]


class Wish(Projection):
    productId: Id
    stateVersion: Number


class Wishlist(Projection):
    items: list[Wish]


class Seasoning(Projection):
    seasoningId: Id  # the semanticId of a recipe ingredient
    dictionaryVersion: Id


class Pantry(Projection):
    items: list[Seasoning]


class PreferenceContext(Projection):
    schemaVersion: Literal["1.0"]
    userId: Id
    versions: Versions
    personalization: Personalization
    generalPreference: General
    safety: Safety
    wishlist: Wishlist
    pantry: Pantry = Pantry(items=[])  # without it nothing is assumed to be at home

    @property
    def pantry_ids(self) -> frozenset[str]:
        return frozenset(item.seasoningId for item in self.pantry.items)

    def evidence(self, candidate):
        """Return only positive, current-version evidence for this exact product."""
        if not self.compatible(candidate):
            return [], 0.0
        labels, score = [], 0.0
        if candidate.product.productId in {w.productId for w in self.wishlist.items}:
            labels.append("찜한 상품")
            score += 8
        if self.personalization.personalizationUnlocked:
            weights = {w.attributeId: float(w.weight) for w in self.generalPreference.attributeWeights}
            for key, label in sorted(candidate.attributeLabels.items()):
                weight = weights.get(key, 0)
                score += weight * 8 / max(1, len(candidate.attributeLabels))
                if weight > 0:
                    labels.append(label)
        return list(dict.fromkeys(labels)), score

    def compatible(self, candidate):
        return (candidate.dictionaryVersion == self.versions.dictionaryVersion
                and candidate.catalogVersion == self.versions.catalogVersion)

    def allows(self, candidate):
        # Pending safety exclusions are also withheld; uncertainty never becomes a reason.
        if not self.compatible(candidate):
            return False
        # Allergen codes have their own dictionary; it never equals the attribute dictionary.
        if any(a.dictionaryVersion != candidate.safetyMetadataVersion for a in self.safety.allergens):
            return False
        if {a.allergenId for a in self.safety.allergens} & set(candidate.allergenCodes):
            return False
        for exclusion in self.safety.confirmedExclusions + self.safety.pendingExclusions:
            if exclusion.targetKind == "PRODUCT":
                if exclusion.targetId == candidate.product.productId:
                    return False
            elif (exclusion.dictionaryVersion != candidate.dictionaryVersion
                  or exclusion.targetId in candidate.ingredientIds):
                return False
        return True


async def read_context(client: httpx.AsyncClient, owner: str, internal_key: str):
    path = f"/internal/v1/preferences/users/{quote(owner, safe='')}/combination-context"
    headers = {"X-Internal-Key": internal_key}
    try:
        # A read-only call: retry once on a timeout, connection error or 5xx, never on a bad request.
        try:
            response = await client.get(path, headers=headers)
        except (httpx.TimeoutException, httpx.NetworkError, httpx.RemoteProtocolError):
            response = None
        if response is None or response.status_code >= 500:
            response = await client.get(path, headers=headers)
        if response.status_code != 200:
            raise ValueError("context unavailable")
        context = PreferenceContext.model_validate(response.json())
        if context.userId != owner or not response.headers.get("Preference-Profile-Version", "").isdigit():
            raise ValueError("context identity/version invalid")
        return context
    except (httpx.HTTPError, ValueError, TypeError, ValidationError, ArithmeticError):
        raise CombinationError(503, "PREFERENCE_CONTEXT_UNAVAILABLE") from None


async def load_context(settings, owner):
    if not settings.preference_service_url:
        return None
    async with httpx.AsyncClient(base_url=settings.preference_service_url, timeout=5,
                                 trust_env=False) as client:
        return await read_context(client, owner, settings.internal_key)
