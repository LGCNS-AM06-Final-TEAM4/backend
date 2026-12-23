from collections.abc import Sequence
from dataclasses import dataclass, field
from typing import Protocol


@dataclass(slots=True)
class CandidateItem:
    product_id: int
    name: str
    price: int
    features: dict[str, float] = field(default_factory=dict)


@dataclass(slots=True)
class RankedItem:
    candidate: CandidateItem
    score: float


class ProductRanker(Protocol):
    """Score-based Ranking 인터페이스."""

    def rank(
        self,
        candidates: Sequence[CandidateItem],
        weights: dict[str, float],
    ) -> list[RankedItem]: ...


class ScoreBasedRanker:
    """가중치 합산 기반 상품 후보 우선순위 계산기 골격."""

    def rank(
        self,
        candidates: Sequence[CandidateItem],
        weights: dict[str, float],
    ) -> list[RankedItem]:
        ranked = [
            RankedItem(
                candidate=item,
                score=sum(item.features.get(key, 0.0) * weight for key, weight in weights.items()),
            )
            for item in candidates
        ]
        return sorted(ranked, key=lambda entry: entry.score, reverse=True)
