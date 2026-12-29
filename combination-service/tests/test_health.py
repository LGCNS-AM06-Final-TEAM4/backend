from collections.abc import Iterator

import pytest
from httpx import ASGITransport, AsyncClient

from app.core.config import Settings, get_settings
from app.main import create_app


@pytest.fixture(autouse=True)
def _configure_test_env(monkeypatch: pytest.MonkeyPatch) -> Iterator[None]:
    monkeypatch.setenv("DB_PASSWORD", "test-db-password")
    monkeypatch.setenv("LLM_MODE", "mock")
    monkeypatch.delenv("OPENAI_MODEL", raising=False)
    monkeypatch.delenv("STT_BACKEND", raising=False)
    monkeypatch.delenv("OPENAI_STT_MODEL", raising=False)
    monkeypatch.delenv("STT_POSTPROCESS_ENABLED", raising=False)
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


@pytest.mark.asyncio
async def test_health_endpoint() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.get("/health")

    assert response.status_code == 200
    assert response.json() == {"status": "UP", "service": "combination-service"}


@pytest.mark.asyncio
async def test_actuator_health_endpoint() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.get("/actuator/health")

    assert response.status_code == 200
    assert response.json() == {"status": "UP", "service": "combination-service"}


@pytest.mark.asyncio
async def test_combinations_health_endpoint() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.get("/api/v1/combinations/health")

    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "UP"
    assert body["service"] == "combination-service"
    assert body["model"] == "gpt-5.4-mini"
    assert body["image_model"] == "@cf/black-forest-labs/flux-1-schnell"
    assert body["whisper_model"] == "medium"
    assert body["stt_backend"] == "openai"
    assert body["stt_model"] == "gpt-4o-mini-transcribe"
    assert body["stt_postprocess_enabled"] is True


@pytest.mark.asyncio
async def test_combinations_health_endpoint_local_stt(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("STT_BACKEND", "local")
    monkeypatch.setenv("STT_POSTPROCESS_ENABLED", "false")
    get_settings.cache_clear()

    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.get("/api/v1/combinations/health")

    assert response.status_code == 200
    body = response.json()
    assert body["whisper_model"] == "medium"
    assert body["stt_backend"] == "local"
    assert body["stt_model"] == "medium"
    assert body["stt_postprocess_enabled"] is False


@pytest.mark.asyncio
async def test_metrics_endpoint() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        await client.get("/health")
        response = await client.get("/metrics")

    assert response.status_code == 200
    assert "text/plain" in response.headers["content-type"]
    assert "combination_http_requests_total" in response.text


@pytest.mark.asyncio
async def test_unmatched_route_uses_fixed_metric_label() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        not_found = await client.get("/does-not-exist/random-slug-98765")
        metrics = await client.get("/metrics")

    assert not_found.status_code == 404
    assert 'path="unmatched"' in metrics.text
    assert "random-slug-98765" not in metrics.text


def test_redis_url_tls_and_local_schemes() -> None:
    local_settings = Settings(_env_file=None, db_password="test-db-password")
    assert local_settings.resolved_redis_url == "redis://localhost:6379/0"

    ssl_flag_settings = Settings(
        _env_file=None,
        db_password="test-db-password",
        redis_host="valkey.internal",
        redis_ssl=True,
    )
    assert ssl_flag_settings.resolved_redis_url == "rediss://valkey.internal:6379/0"

    explicit_tls_settings = Settings(
        _env_file=None,
        db_password="test-db-password",
        redis_url="rediss://yorijori-valkey.apn2.cache.amazonaws.com:6379/0",
    )
    assert (
        explicit_tls_settings.resolved_redis_url
        == "rediss://yorijori-valkey.apn2.cache.amazonaws.com:6379/0"
    )

    invalid_settings = Settings(
        _env_file=None,
        db_password="test-db-password",
        redis_url="http://invalid:6379",
    )
    with pytest.raises(ValueError, match="redis:// or rediss://"):
        _ = invalid_settings.resolved_redis_url
