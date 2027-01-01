import json
from collections.abc import Iterator
from types import SimpleNamespace

import pytest

from app.core.config import get_settings
from app.services import llm_client as llm_client_module
from app.services.image_client import CloudflareImageClient
from app.services.llm_client import OpenAILLMClient
from app.services.stt_service import WhisperSTTService


@pytest.fixture(autouse=True)
def _reset_settings_cache() -> Iterator[None]:
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


@pytest.mark.asyncio
async def test_llm_client_mock_mode_returns_deterministic_response_without_network(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("DB_PASSWORD", "x")
    monkeypatch.setenv("LLM_MODE", "mock")
    monkeypatch.setenv("OPENAI_API_KEY", "replace-with-local-openai-key")
    monkeypatch.delenv("OPENAI_MODEL", raising=False)
    monkeypatch.delenv("OPENAI_EXTRACT_MODEL", raising=False)
    monkeypatch.delenv("OPENAI_CONCEPT_MODEL", raising=False)

    def _forbid_openai(*args: object, **kwargs: object) -> None:
        raise AssertionError("AsyncOpenAI must not be called in mock mode")

    monkeypatch.setattr(llm_client_module, "AsyncOpenAI", _forbid_openai)

    client = OpenAILLMClient()
    first = await client.generate_text("hi")
    second = await client.generate_text("hi")

    assert first == second
    payload = json.loads(first)
    assert payload["mode"] == "mock"
    assert payload["task"] == "default"
    assert payload["model"] == "gpt-5.4-mini"
    assert "hi" in payload["message"]


@pytest.mark.asyncio
async def test_llm_client_mock_mode_supports_extract_and_concept_tasks(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("DB_PASSWORD", "x")
    monkeypatch.setenv("LLM_MODE", "mock")
    monkeypatch.setenv("OPENAI_API_KEY", "replace-with-local-openai-key")
    monkeypatch.setenv("OPENAI_EXTRACT_MODEL", "gpt-5.4-nano")
    monkeypatch.setenv("OPENAI_CONCEPT_MODEL", "gpt-5.4")

    def _forbid_openai(*args: object, **kwargs: object) -> None:
        raise AssertionError("AsyncOpenAI must not be called in mock mode")

    monkeypatch.setattr(llm_client_module, "AsyncOpenAI", _forbid_openai)

    extract_payload = json.loads(await OpenAILLMClient(task="extract").generate_text("비 오는 날 야식"))
    assert extract_payload["mode"] == "mock"
    assert extract_payload["task"] == "extract"
    assert extract_payload["model"] == "gpt-5.4-nano"
    assert extract_payload["conditions"]["situation"] == "비 오는 날 야식"

    concept_payload = json.loads(await OpenAILLMClient(task="concept").generate_text("비 오는 날 야식"))
    assert concept_payload["mode"] == "mock"
    assert concept_payload["task"] == "concept"
    assert concept_payload["model"] == "gpt-5.4"
    assert concept_payload["concepts"]


def test_llm_client_selects_task_and_explicit_models(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("DB_PASSWORD", "x")
    monkeypatch.setenv("LLM_MODE", "mock")
    monkeypatch.setenv("OPENAI_MODEL", "gpt-5.4-mini")
    monkeypatch.setenv("OPENAI_EXTRACT_MODEL", "gpt-5.4-nano")
    monkeypatch.setenv("OPENAI_CONCEPT_MODEL", "gpt-5.4")

    assert OpenAILLMClient().model == "gpt-5.4-mini"
    assert OpenAILLMClient(task="extract").model == "gpt-5.4-nano"
    assert OpenAILLMClient(task="concept").model == "gpt-5.4"
    assert OpenAILLMClient(task="extract", model="explicit-model").model == "explicit-model"
    assert OpenAILLMClient(task="concept", model="explicit-model").model == "explicit-model"


@pytest.mark.asyncio
async def test_llm_client_live_mode_lazily_initializes_and_uses_selected_model(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("DB_PASSWORD", "x")
    monkeypatch.setenv("LLM_MODE", "live")
    monkeypatch.setenv("OPENAI_API_KEY", "test-live-api-key")
    monkeypatch.setenv("OPENAI_CONCEPT_MODEL", "gpt-5.4")

    init_calls: list[str] = []
    request_calls: list[dict[str, object]] = []

    class _FakeResponses:
        async def create(
            self,
            *,
            model: str,
            instructions: str | None,
            input: str,
            store: bool,
        ) -> SimpleNamespace:
            request_calls.append(
                {"model": model, "instructions": instructions, "input": input, "store": store}
            )
            return SimpleNamespace(output_text="live-ok")

    class _FakeAsyncOpenAI:
        def __init__(self, *, api_key: str) -> None:
            init_calls.append(api_key)
            self.responses = _FakeResponses()

    monkeypatch.setattr(llm_client_module, "AsyncOpenAI", _FakeAsyncOpenAI)

    client = OpenAILLMClient(task="concept")
    assert init_calls == []

    result = await client.generate_text("hello", system_prompt="sys")
    assert result == "live-ok"
    assert init_calls == ["test-live-api-key"]
    assert request_calls == [
        {"model": "gpt-5.4", "instructions": "sys", "input": "hello", "store": False}
    ]


def test_service_clients_handle_empty_string_arguments_without_attribute_error(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("DB_PASSWORD", raising=False)

    llm = OpenAILLMClient(api_key="test-key", model="", llm_mode="live")
    assert llm.model == ""

    image = CloudflareImageClient(account_id="acc", api_token="tok", model="")
    assert image.endpoint == "https://api.cloudflare.com/client/v4/accounts/acc/ai/run/"

    stt = WhisperSTTService(model_size="", device="", compute_type="")
    assert stt._model_size == ""
    assert stt._device == ""
    assert stt._compute_type == ""
