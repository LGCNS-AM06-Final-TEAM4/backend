from dataclasses import dataclass, field
from typing import Protocol


@dataclass(slots=True)
class ExtractedContext:
    raw_text: str
    headcount: int | None = None
    occasion: str | None = None
    dietary_constraints: list[str] = field(default_factory=list)
    evidence_spans: list[str] = field(default_factory=list)


class ContextExtractor(Protocol):
    """LangExtract + Hybrid Extraction (Rule-based + LLM) 인터페이스."""

    async def extract(self, text: str) -> ExtractedContext: ...


class HybridContextExtractor:
    """규칙 기반 1차 추출과 LangExtract/LLM 보강을 결합하는 추출기 골격."""

    async def extract(self, text: str) -> ExtractedContext:
        cleaned = text.strip()
        if not cleaned:
            raise ValueError("Input text must not be empty")
        return ExtractedContext(raw_text=cleaned, evidence_spans=[cleaned])
