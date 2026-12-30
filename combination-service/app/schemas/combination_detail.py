"""Pure CMB-011 input/output models. No persistence, authentication or HTTP dependencies."""

import re
from datetime import datetime
from typing import Annotated, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, field_validator, model_validator


def nonblank(value: str) -> str:
    if not value.strip() or value != value.strip():
        raise ValueError("must be nonblank without surrounding whitespace")
    return value


Identifier = Annotated[str, Field(strict=True, min_length=1), AfterValidator(nonblank)]
ProductIdentifier = Annotated[
    str,
    Field(strict=True, min_length=1, max_length=64),
    AfterValidator(nonblank),
]
SkuIdentifier = Annotated[
    str,
    Field(strict=True, min_length=1, max_length=64),
    AfterValidator(nonblank),
]
Money = Annotated[int, Field(strict=True, ge=0)]
Quantity = Annotated[int, Field(strict=True, ge=1)]
WarningCode = Literal["ALLERGY", "CANNOT_EAT"]


class DetailModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True)


class ItemAssignment(DetailModel):
    itemId: Identifier
    productId: ProductIdentifier
    skuId: SkuIdentifier | None
    role: Literal["MAIN", "SIDE"]
    excluded: bool


class SliderLevel(DetailModel):
    level: Money
    includedItemIds: list[Identifier]
    totalAmount: Money
    reasonMessage: str | None = None


class SideReason(DetailModel):
    itemId: Identifier
    kind: Literal["SNACK", "DRINK"]
    reasonMessage: Identifier
    basis: Literal["PREFERENCE", "PAIRING"]
    matchedPreferences: list[Identifier]


class RecommendationGeneration(DetailModel):
    provider: Literal["OPENAI", "MOCK"]
    model: Identifier
    promptVersion: Identifier
    preferenceEpoch: Identifier | None = None
    preferenceRevision: Identifier | None = None
    catalogVersion: Identifier | None = None
    dictionaryVersion: Identifier | None = None


class DetailContext(DetailModel):
    combinationId: Annotated[Identifier, Field(max_length=64)]
    title: Annotated[Identifier, Field(max_length=255)]
    imageUrl: str | None
    saved: bool
    version: Quantity
    draftSavedAt: str
    sliderLevel: Money
    sliderLevels: list[SliderLevel]
    items: list[ItemAssignment]
    pantryLabels: dict[Identifier, Identifier]
    sideRecommendations: list[SideReason] = Field(default_factory=list)
    recommendationGeneration: RecommendationGeneration | None = None
    situationKey: Annotated[Identifier, Field(max_length=100)] = "GENERAL"
    mode: Literal["COOK", "PREPARED"] = "COOK"
    servings: Quantity = 1

    @field_validator("draftSavedAt")
    @classmethod
    def timezone_required(cls, value):
        if datetime.fromisoformat(value).utcoffset() is None:
            raise ValueError("draftSavedAt requires an ISO-8601 timezone")
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z", value):
            raise ValueError("draftSavedAt requires UTC seconds")
        return value


class CurrentProduct(DetailModel):
    productId: Identifier
    skuId: Identifier | None
    name: Identifier
    imageUrl: str | None
    price: Money | None
    discountPrice: Money | None
    saleStatus: Literal["ON_SALE", "SOLD_OUT", "UNKNOWN"]
    soldOut: bool | None
    warnings: list[WarningCode]
    allergyNames: list[Identifier] = Field(default_factory=list)
    allergyChecked: bool
    categoryId: Identifier | None = None


class CombinationItem(DetailModel):
    itemId: Identifier
    productId: Identifier
    skuId: Identifier | None
    name: Identifier
    imageUrl: str | None
    price: Money | None
    discountPrice: Money
    quantity: Quantity
    amount: Money
    soldOut: bool
    warnings: list[WarningCode] = Field(description="알레르기/비선호 경고 코드 목록")
    allergyNames: list[Identifier] = Field(
        description="사용자 알레르기 조건과 실제 일치한 원인 알레르기 이름 목록 (일치 없으면 빈 배열)"
    )


class RecommendedSide(SideReason):
    addedAtLevel: Quantity
    item: CombinationItem


class CombinationDetail(DetailModel):
    combinationId: Annotated[Identifier, Field(max_length=64)]
    title: Annotated[Identifier, Field(max_length=255)]
    imageUrl: str | None
    saved: bool
    version: Quantity
    draftSavedAt: str
    itemCount: Money
    totalAmount: Money
    soldOutCount: Money
    sliderLevel: Money
    sliderLevels: list[SliderLevel]
    mainItems: list[CombinationItem]
    sideItems: list[CombinationItem]
    excludedItems: list[CombinationItem]
    pantryExcludedIngredients: list[str]
    sideRecommendations: list[RecommendedSide] = Field(default_factory=list)
    recommendationGeneration: RecommendationGeneration | None = None


class CombinationUpdate(DetailModel):
    title: Annotated[str, Field(strict=True, min_length=1, max_length=255),
                     AfterValidator(nonblank)] | None = None
    sliderLevel: Annotated[int, Field(strict=True)] | None = None

    @model_validator(mode="after")
    def require_change(self):
        if self.title is None and self.sliderLevel is None:
            raise ValueError("title or sliderLevel is required")
        if any(getattr(self, name) is None for name in self.model_fields_set):
            raise ValueError("explicit null is not allowed")
        return self


class CombinationUpdateResult(DetailModel):
    combinationId: Annotated[Identifier, Field(max_length=64)]
    title: Annotated[Identifier, Field(max_length=255)]
    sliderLevel: Money
    itemCount: Money
    totalAmount: Money
    includedItemIds: list[Identifier]
    version: Quantity
    draftSavedAt: str


class CombinationSave(DetailModel):
    saved: bool


class CombinationSaveResult(DetailModel):
    combinationId: Annotated[Identifier, Field(max_length=64)]
    saved: bool
    version: Quantity
    eventId: Annotated[Identifier, Field(max_length=64)]


class SnapshotItem(DetailModel):
    productId: ProductIdentifier
    skuId: SkuIdentifier | None
    quantity: Quantity
    role: Literal["MAIN", "SIDE"]


class CombinationSnapshot(DetailModel):
    combinationId: Annotated[Identifier, Field(max_length=64)]
    title: Annotated[Identifier, Field(max_length=255)]
    imageUrl: str | None
    version: Quantity
    situationKey: Annotated[Identifier, Field(max_length=100)]
    mode: Literal["COOK", "PREPARED"]
    servings: Quantity
    items: list[SnapshotItem]
    allergyWarningCount: Money
    cannotEatWarningCount: Money
