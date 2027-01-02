import asyncio
import json
from copy import deepcopy
from time import monotonic
from typing import Literal

from openai import APITimeoutError, AsyncOpenAI

from app.core.config import Settings, get_settings
from app.core.metrics import record_ai_call

LLMMode = Literal["mock", "live"]
LLMTask = Literal["default", "extract", "concept", "recommendation"]


class OpenAILLMClient:
    """OpenAI 비동기 호출 래퍼 (mock/live 분기 및 작업별 모델 선택 지원)."""

    def __init__(
        self,
        api_key: str | None = None,
        model: str | None = None,
        llm_mode: LLMMode | None = None,
        task: LLMTask = "default",
    ) -> None:
        settings = (
            get_settings()
            if (api_key is None or model is None or llm_mode is None)
            else None
        )
        self._llm_mode: LLMMode = (
            llm_mode if llm_mode is not None else settings.llm_mode  # type: ignore[union-attr]
        )
        if self._llm_mode not in ("mock", "live"):
            raise ValueError(f"Unsupported llm_mode: {self._llm_mode}")

        self._api_key = (
            api_key if api_key is not None else settings.openai_api_key  # type: ignore[union-attr]
        )
        self._task: LLMTask = task
        self._model = (
            model if model is not None else self._resolve_task_model(settings, task)  # type: ignore[arg-type]
        )
        self._client: AsyncOpenAI | None = None

    @staticmethod
    def _resolve_task_model(settings: Settings, task: LLMTask) -> str:
        if task == "extract":
            return settings.resolved_extract_model
        if task == "concept":
            return settings.resolved_concept_model
        if task == "recommendation":
            return settings.resolved_recommendation_model
        if task == "default":
            return settings.openai_model
        raise ValueError(f"Unsupported LLM task: {task}")

    @property
    def model(self) -> str:
        return self._model

    @property
    def llm_mode(self) -> LLMMode:
        return self._llm_mode

    @property
    def task(self) -> LLMTask:
        return self._task

    def _get_client(self) -> AsyncOpenAI:
        api_key = self._api_key.strip()
        if not api_key or api_key.startswith("replace-with-"):
            raise RuntimeError("OPENAI_API_KEY is not configured")
        if self._client is None:
            self._client = AsyncOpenAI(api_key=api_key)
        return self._client

    def _build_mock_response(self, prompt: str) -> str:
        cleaned_prompt = prompt.strip()
        if self._task == "extract":
            payload: dict[str, object] = {
                "mode": "mock",
                "task": "extract",
                "model": self._model,
                "summary": "목업 조건 추출 결과",
                "conditions": {
                    "situation": cleaned_prompt or "기본 식사 상황",
                    "servings": 2,
                    "excluded_ingredients": [],
                },
            }
        elif self._task == "concept":
            payload = {
                "mode": "mock",
                "task": "concept",
                "model": self._model,
                "concepts": [
                    {
                        "title": "목업 추천 컨셉",
                        "description": f"입력 기반 목업 컨셉: {cleaned_prompt or '기본 요청'}",
                    }
                ],
            }
        else:
            payload = {
                "mode": "mock",
                "task": "default",
                "model": self._model,
                "message": f"[목업 응답] {cleaned_prompt or '요청 확인'}",
            }
        return json.dumps(payload, ensure_ascii=False)

    async def generate_text(self, prompt: str, system_prompt: str = "") -> str:
        if self._llm_mode == "mock":
            return self._build_mock_response(prompt)
        client = self._get_client()
        response = await client.responses.create(
            model=self._model,
            instructions=system_prompt or None,
            input=prompt,
            store=False,
        )
        return response.output_text

    async def generate_json(
        self, prompt: str, system_prompt: str, schema: dict, *, mock_response: dict,
        timeout: float = 60.0, max_output_tokens: int = 4000, metrics: dict | None = None,
    ) -> dict:
        """One structured Responses request; no automatic retries or live fallback.

        A live call fills `metrics` with model, tokens, latency and status, never with content.
        """
        if self._llm_mode == "mock":
            return deepcopy(mock_response)
        client = self._get_client().with_options(max_retries=0, timeout=timeout)
        metrics = {} if metrics is None else metrics
        metrics.update(model=self._model, status="ERROR")
        started = monotonic()
        try:
            response = await client.responses.create(
                model=self._model, instructions=system_prompt, input=prompt, store=False,
                max_output_tokens=max_output_tokens,
                text={"format": {"type": "json_schema", "name": "side_reasons",
                                 "strict": True, "schema": schema}},
            )
            # Refused and cut-off answers are billed too.
            usage = getattr(response, "usage", None)
            if usage is not None:
                metrics.update(input_tokens=usage.input_tokens, output_tokens=usage.output_tokens)
            if response.status != "completed" or not response.output_text:
                raise ValueError("Recommendation response incomplete or refused")
            value = json.loads(response.output_text)
            if not isinstance(value, dict):
                raise TypeError("Expected a structured object")
            metrics["status"] = "SUCCESS"
            return value
        except APITimeoutError:
            metrics["status"] = "TIMEOUT"
            raise
        except asyncio.CancelledError:  # stopped by the caller's own time limit
            metrics["status"] = "CANCELED"
            raise
        finally:
            metrics["latency_ms"] = round((monotonic() - started) * 1000)
            record_ai_call("side_reasons", metrics)

    async def aclose(self) -> None:
        if self._client is not None:
            await self._client.close()
            self._client = None
