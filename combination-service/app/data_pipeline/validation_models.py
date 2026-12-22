"""Report models contain identifiers and codes, never copied product attributes."""
from dataclasses import dataclass, field
from typing import Any


@dataclass
class SourceRow:
    line: int
    value: dict[str, Any] | None
    error: str | None = None


@dataclass(frozen=True)
class Finding:
    scope: str
    source_line: int
    code: str
    field: str | None = None
    product_id: str | None = None
    recipe_id: str | None = None


@dataclass
class ProductResult:
    source_line: int
    product_id: str | None
    loadable: bool = False
    recommendable: bool = False
    sale_status: str = 'UNKNOWN'
    errors: list[Finding] = field(default_factory=list)
    recommendation_exclusions: list[Finding] = field(default_factory=list)
    review_required: list[Finding] = field(default_factory=list)


@dataclass
class ValidationRun:
    products: list[ProductResult]
    additional_errors: list[Finding]
    additional_reviews: list[Finding]
    summary: dict[str, Any]
