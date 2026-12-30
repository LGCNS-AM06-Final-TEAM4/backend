"""Trusted worker inputs, never accepted from a public FE request."""

from typing import Annotated, Literal

from pydantic import Field

from app.schemas.combination_detail import (
    CurrentProduct,
    DetailContext,
    DetailModel,
    Identifier,
    Quantity,
)


class RecommendationProfile(DetailModel):
    situation: Annotated[Identifier, Field(max_length=100)]
    recipeNames: Annotated[list[Identifier], Field(min_length=1, max_length=10)]
    shortLikes: list[Identifier] = Field(default_factory=list, max_length=30)
    longLikes: list[Identifier] = Field(default_factory=list, max_length=30)
    dislikes: list[Identifier] = Field(default_factory=list, max_length=30)
    # Filled from the job's "avoid". A diet or a food group expands to many codes.
    exclusions: list[Identifier] = Field(default_factory=list, max_length=100)
    allergyCodes: list[Identifier] = Field(default_factory=list, max_length=100)
    excludedFoodCodes: list[Identifier] = Field(default_factory=list, max_length=100)
    expectedSides: list[Identifier] = Field(default_factory=list, max_length=30)
    snackCount: Annotated[int, Field(strict=True, ge=0, le=5)] = 1
    drinkCount: Annotated[int, Field(strict=True, ge=0, le=5)] = 1


class SideCandidate(DetailModel):
    product: CurrentProduct
    kind: Literal["SNACK", "DRINK"]
    categoryLeaf: Identifier
    department: Identifier
    quantity: Quantity
    categoryId: Identifier | None = None
    tags: list[Identifier] = Field(default_factory=list, max_length=30)
    ingredientNames: list[Identifier] = Field(default_factory=list, max_length=50)
    allergenCodes: list[Identifier] = Field(default_factory=list, max_length=30)
    attributeLabels: dict[Identifier, Identifier] = Field(default_factory=dict)
    ingredientIds: list[Identifier] = Field(default_factory=list)
    dictionaryVersion: Identifier | None = None  # attribute/ingredient dictionary
    safetyMetadataVersion: Identifier | None = None  # allergen dictionary, versioned separately
    catalogVersion: Identifier | None = None


class CombinationGenerationInput(DetailModel):
    owner: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,64}$", strict=True)]
    calculation: dict
    context: DetailContext
    mainProducts: Annotated[list[CurrentProduct], Field(min_length=1, max_length=100)]
    sideCandidates: Annotated[list[SideCandidate], Field(max_length=200)]
    profile: RecommendationProfile
