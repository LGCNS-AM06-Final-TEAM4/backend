import asyncio
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import httpx
import pytest

from app.core.cloud_discovery import EurekaClient, fetch_config, settings_with_config
from app.core.config import Settings
from app.services.side_recommendations import explain_sides


def test_fetch_config_merges_property_sources(monkeypatch):
    seen = {}

    class Response:
        def raise_for_status(self):
            return None

        def json(self):
            return {
                "propertySources": [
                    {"source": {"openai.model": "profile-model"}},
                    {"source": {"OPENAI_MODEL": "default-model", "openai.timeout-seconds": 20}},
                ]
            }

    def fake_get(url, **kwargs):
        seen["url"] = url
        seen["kwargs"] = kwargs
        return Response()

    monkeypatch.setattr(httpx, "get", fake_get)
    settings = Settings(
        _env_file=None,
        db_password="test",
        config_server_uri="http://config.internal:8888",
        app_name="combination-service",
        spring_profiles_active="dev",
    )

    config = fetch_config(settings)

    assert seen["url"] == "http://config.internal:8888/combination-service/dev"
    assert config["OPENAI_MODEL"] == "profile-model"
    assert config["OPENAI_TIMEOUT_SECONDS"] == 20


def test_settings_with_config_applies_remote_values(monkeypatch):
    monkeypatch.delenv("OPENAI_MODEL", raising=False)
    monkeypatch.setattr("app.core.cloud_discovery.dotenv_values", lambda path: {})

    monkeypatch.setattr(
        "app.core.cloud_discovery.fetch_config",
        lambda settings: {"OPENAI_MODEL": "remote-model", "TRUST_GATEWAY": True},
    )
    settings = Settings(_env_file=None, db_password="test", trust_gateway=False)

    merged = settings_with_config(settings)

    assert merged.openai_model == "remote-model"
    assert merged.trust_gateway is False


def test_settings_with_config_keeps_environment_values(monkeypatch):
    monkeypatch.setenv("openai_model", "env-model")
    monkeypatch.setattr("app.core.cloud_discovery.dotenv_values", lambda path: {"OPENAI_TIMEOUT_SECONDS": "30"})
    monkeypatch.setattr(
        "app.core.cloud_discovery.fetch_config",
        lambda settings: {"OPENAI_MODEL": "remote-model", "OPENAI_TIMEOUT_SECONDS": 60},
    )
    settings = Settings(_env_file=None, db_password="test", openai_timeout_seconds=30)

    merged = settings_with_config(settings)

    assert merged.openai_model == "env-model"
    assert merged.openai_timeout_seconds == 30


@pytest.mark.asyncio
async def test_remote_openai_settings_reach_recommendation_request(monkeypatch):
    for name in ("OPENAI_MODEL", "OPENAI_TIMEOUT_SECONDS", "OPENAI_MAX_OUTPUT_TOKENS"):
        monkeypatch.delenv(name, raising=False)
        monkeypatch.delenv(name.lower(), raising=False)
    monkeypatch.setattr("app.core.cloud_discovery.dotenv_values", lambda path: {})
    monkeypatch.setattr(httpx, "get", lambda url, **kwargs: httpx.Response(
        200,
        request=httpx.Request("GET", url),
        json={"propertySources": [{"source": {
            "openai.model": "remote-model",
            "openai.timeout-seconds": 27,
            "openai.max-output-tokens": 1200,
        }}]},
    ))
    settings = settings_with_config(Settings(
        _env_file=None,
        db_password="test",
        llm_mode="live",
        openai_api_key="test",
        openai_recommendation_model=None,
        config_server_uri="http://config.internal:8888",
    ))

    sdk = Mock()
    sdk.close = AsyncMock()
    create = AsyncMock(return_value=SimpleNamespace(
        status="completed",
        output_text=json.dumps({"reasons": [{
            "itemId": "side-p1",
            "kind": "SNACK",
            "reasonMessage": "Example recommendation",
            "basis": "PREFERENCE",
            "matchedPreferences": ["crunch"],
        }]}),
    ))
    sdk.with_options.return_value.responses.create = create
    monkeypatch.setattr("app.services.llm_client.AsyncOpenAI", lambda **kwargs: sdk)
    candidate = SimpleNamespace(
        product=SimpleNamespace(productId="p1", name="Snack"), kind="SNACK", categoryLeaf="Snack",
        attributeLabels={},
    )
    profile = SimpleNamespace(situation="lunch", recipeNames=["Recipe"])

    result = await explain_sides([(candidate, {"matchedPreferences": ["crunch"]})], profile, settings)

    assert result[0].itemId == "side-p1"
    sdk.with_options.assert_called_once_with(max_retries=0, timeout=27)
    create.assert_awaited_once()
    assert create.await_args.kwargs["model"] == "remote-model"
    assert create.await_args.kwargs["max_output_tokens"] == 1200


def test_settings_with_config_fail_fast(monkeypatch):
    def fail(settings):
        raise httpx.ConnectError("config unavailable")

    monkeypatch.setattr("app.core.cloud_discovery.fetch_config", fail)
    settings = Settings(
        _env_file=None,
        db_password="test",
        config_server_fail_fast=True,
    )

    with pytest.raises(httpx.ConnectError):
        settings_with_config(settings)


def test_eureka_registers_renews_recovers_and_cleans_up(monkeypatch):
    calls = []
    async_client = httpx.AsyncClient

    settings = Settings(
        _env_file=None,
        db_password="test",
        app_name="combination-service",
        server_port=8085,
        eureka_client_enabled=True,
        eureka_uri="http://eureka.internal:8761/eureka/",
        eureka_instance_hostname="combination.internal",
        eureka_instance_ip="10.0.1.25",
    ).model_copy(update={"eureka_lease_renewal_seconds": 0.01})

    async def exercise():
        registered_again = asyncio.Event()

        def handle(request):
            calls.append(request)
            if len(calls) == 3:
                registered_again.set()
            return httpx.Response(404 if request.method == "PUT" else 204)

        monkeypatch.setattr(
            httpx, "AsyncClient", lambda **kwargs: async_client(transport=httpx.MockTransport(handle), **kwargs)
        )
        client = EurekaClient(settings)
        client.start()
        try:
            await asyncio.wait_for(registered_again.wait(), timeout=2)
        finally:
            await client.stop()

    asyncio.run(exercise())

    assert [request.method for request in calls[:3]] == ["POST", "PUT", "POST"]
    assert calls[-1].method == "DELETE"
    assert str(calls[0].url) == "http://eureka.internal:8761/eureka/apps/COMBINATION-SERVICE"
    assert calls[1].url == calls[-1].url
    payload = json.loads(calls[0].content)["instance"]
    assert payload["status"] == "UP"
    assert payload["app"] == "COMBINATION-SERVICE"
    assert payload["ipAddr"] == "10.0.1.25"
    assert payload["hostName"] == payload["ipAddr"]
    assert payload["healthCheckUrl"] == "http://10.0.1.25:8085/actuator/health/readiness"
    assert payload["port"] == {"$": 8085, "@enabled": "true"}
