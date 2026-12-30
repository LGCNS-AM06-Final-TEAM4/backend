import pytest
from pydantic import ValidationError
from redis.connection import parse_url
from sqlalchemy.engine.url import make_url

from app.core import config as config_module
from app.core.config import Settings


def test_config_uses_lazy_loading_without_module_level_settings() -> None:
    assert not hasattr(config_module, "settings")


def test_db_password_is_required(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("DB_PASSWORD", raising=False)

    with pytest.raises(ValidationError):
        Settings(_env_file=None)

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="")


def test_llm_mode_mock_allows_empty_or_placeholder_key() -> None:
    empty_key = Settings(_env_file=None, db_password="pw", llm_mode="mock", openai_api_key="")
    assert empty_key.llm_mode == "mock"

    placeholder = Settings(
        _env_file=None,
        db_password="pw",
        llm_mode="mock",
        openai_api_key="replace-with-local-openai-key",
    )
    assert placeholder.llm_mode == "mock"


@pytest.mark.parametrize(
    "invalid_key",
    ["", "   ", "replace-with-local-openai-key", "replace-with-real-key"],
)
def test_llm_mode_live_rejects_missing_or_placeholder_key(invalid_key: str) -> None:
    with pytest.raises(ValidationError, match="OPENAI_API_KEY"):
        Settings(
            _env_file=None,
            db_password="pw",
            llm_mode="live",
            openai_api_key=invalid_key,
        )


def test_llm_mode_live_accepts_configured_key() -> None:
    settings = Settings(
        _env_file=None,
        db_password="pw",
        llm_mode="live",
        openai_api_key="test-live-api-key-value",
    )
    assert settings.llm_mode == "live"
    assert settings.openai_api_key == "test-live-api-key-value"


def test_redis_password_url_encodes_special_characters() -> None:
    raw_password = "p@ss:/#?&+ %"
    plain = Settings(
        _env_file=None,
        db_password="pw",
        redis_host="valkey",
        redis_port=6379,
        redis_ssl=False,
        redis_password=raw_password,
    )
    assert plain.resolved_redis_url == "redis://:p%40ss%3A%2F%23%3F%26%2B%20%25@valkey:6379/0"
    assert parse_url(plain.resolved_redis_url)["password"] == raw_password

    tls = Settings(
        _env_file=None,
        db_password="pw",
        redis_host="valkey.internal",
        redis_port=6379,
        redis_ssl=True,
        redis_password=raw_password,
    )
    assert tls.resolved_redis_url == "rediss://:p%40ss%3A%2F%23%3F%26%2B%20%25@valkey.internal:6379/0"
    assert parse_url(tls.resolved_redis_url)["password"] == raw_password


def test_database_and_redis_urls_round_trip_password_with_space_plus_and_at() -> None:
    raw_password = "p w+1@a"
    raw_username = "svc user+1@a"
    settings = Settings(
        _env_file=None,
        db_username=raw_username,
        db_password=raw_password,
        redis_password=raw_password,
    )

    parsed_db_url = make_url(settings.database_url)
    assert parsed_db_url.username == raw_username
    assert parsed_db_url.password == raw_password
    assert parse_url(settings.resolved_redis_url)["password"] == raw_password


def test_openai_model_defaults_and_task_overrides(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("OPENAI_MODEL", raising=False)
    monkeypatch.delenv("OPENAI_EXTRACT_MODEL", raising=False)
    monkeypatch.delenv("OPENAI_CONCEPT_MODEL", raising=False)

    defaults = Settings(_env_file=None, db_password="pw")
    assert defaults.openai_model == "gpt-5.4-mini"
    assert defaults.resolved_extract_model == "gpt-5.4-mini"
    assert defaults.resolved_concept_model == "gpt-5.4-mini"

    overridden = Settings(
        _env_file=None,
        db_password="pw",
        openai_model="gpt-5.4-mini",
        openai_extract_model="gpt-5.4-nano",
        openai_concept_model="gpt-5.4",
    )
    assert overridden.resolved_extract_model == "gpt-5.4-nano"
    assert overridden.resolved_concept_model == "gpt-5.4"


def test_order_save_pending_seconds_defaults_override_and_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("ORDER_SAVE_PENDING_SECONDS", raising=False)
    defaults = Settings(_env_file=None, db_password="pw")
    assert defaults.order_save_pending_seconds == 30

    monkeypatch.setenv("ORDER_SAVE_PENDING_SECONDS", "0")
    disabled = Settings(_env_file=None, db_password="pw")
    assert disabled.order_save_pending_seconds == 0

    monkeypatch.setenv("ORDER_SAVE_PENDING_SECONDS", "45")
    custom = Settings(_env_file=None, db_password="pw")
    assert custom.order_save_pending_seconds == 45

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", order_save_pending_seconds=-1)


def test_stt_settings_defaults_normalization_and_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    for name in (
        "STT_ENABLED",
        "STT_BACKEND",
        "OPENAI_STT_MODEL",
        "STT_POSTPROCESS_ENABLED",
        "OPENAI_STT_POSTPROCESS_MODEL",
        "STT_POSTPROCESS_TIMEOUT_SECONDS",
        "STT_MAX_CONCURRENT",
        "OPENAI_API_KEY",
        "OPENAI_MODEL",
    ):
        monkeypatch.delenv(name, raising=False)

    defaults = Settings(_env_file=None, db_password="pw")
    assert defaults.stt_enabled is False
    assert defaults.stt_backend == "openai"
    assert defaults.openai_stt_model == "gpt-4o-mini-transcribe"
    assert defaults.stt_postprocess_enabled is True
    assert defaults.openai_stt_postprocess_model == ""
    assert defaults.resolved_stt_postprocess_model == "gpt-5.4-mini"
    assert defaults.resolved_stt_model == "gpt-4o-mini-transcribe"
    assert defaults.stt_postprocess_timeout_seconds == 3.5
    assert defaults.stt_max_concurrent == 8
    assert defaults.stt_timeout_seconds == 30
    assert defaults.whisper_model_size == "medium"
    assert defaults.whisper_device == "cpu"
    assert defaults.whisper_compute_type == "int8"

    normalized_openai = Settings(_env_file=None, db_password="pw", stt_backend="  OPENAI  ")
    assert normalized_openai.stt_backend == "openai"

    normalized_local = Settings(
        _env_file=None,
        db_password="pw",
        stt_backend=" Local ",
        openai_stt_postprocess_model="gpt-4o-mini",
    )
    assert normalized_local.stt_backend == "local"
    assert normalized_local.resolved_stt_model == "medium"
    assert normalized_local.resolved_stt_postprocess_model == "gpt-4o-mini"

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", stt_backend="whisper")

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", stt_postprocess_timeout_seconds=0)

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", stt_postprocess_timeout_seconds=-1.5)

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", stt_max_concurrent=0)


def test_evt006_consumer_settings_defaults_overrides_and_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    for key in (
        "EVENT_CONSUMER_ENABLED",
        "EVENT_CATALOG_STREAM",
        "EVENT_CATALOG_EVENT_TYPE",
        "EVENT_CONSUMER_GROUP",
        "EVENT_DEAD_MAX_LEN",
        "EVENT_MAX_ATTEMPTS",
        "EVENT_RETRY_DELAY_SECONDS",
        "EVENT_CLAIM_IDLE_MS",
        "EVENT_UNKNOWN_HOLD_SECONDS",
        "EVENT_CONSUMER_BLOCK_MS",
        "EVENT_CONSUMER_BATCH_SIZE",
        "EVENT_IGNORED_TYPES",
    ):
        monkeypatch.delenv(key, raising=False)

    defaults = Settings(_env_file=None, db_password="pw")
    assert defaults.event_consumer_enabled is None
    assert defaults.should_start_event_consumer is False
    assert defaults.event_catalog_stream == "catalog-events"
    assert defaults.event_catalog_event_type == "ProductChanged"
    assert defaults.event_consumer_group == "combination-service"
    assert defaults.event_dead_stream == "catalog-events:combination-service:dead"
    assert defaults.event_dead_max_len == 1000
    assert defaults.event_max_attempts == 5
    assert defaults.event_retry_delay_seconds == 3.0
    assert defaults.event_claim_idle_ms == 3000
    assert defaults.event_unknown_hold_seconds == 1800.0
    assert defaults.event_consumer_block_ms == 1000
    assert defaults.event_consumer_batch_size == 10
    assert defaults.event_ignored_type_set == frozenset()

    with_url = Settings(_env_file=None, db_password="pw", redis_url="redis://127.0.0.1:6379/0")
    assert with_url.should_start_event_consumer is True

    with_host = Settings(_env_file=None, db_password="pw", redis_host="valkey")
    assert with_host.should_start_event_consumer is True

    with_password = Settings(_env_file=None, db_password="pw", redis_password="secret")
    assert with_password.should_start_event_consumer is True

    forced_on = Settings(_env_file=None, db_password="pw", event_consumer_enabled=True)
    assert forced_on.should_start_event_consumer is True

    custom = Settings(
        _env_file=None,
        db_password="pw",
        redis_url="redis://127.0.0.1:6379/0",
        event_consumer_enabled=False,
        event_ignored_types="LegacyEvent, OtherEvent , ",
    )
    assert custom.event_consumer_enabled is False
    assert custom.should_start_event_consumer is False
    assert custom.event_ignored_type_set == frozenset({"LegacyEvent", "OtherEvent"})

    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", event_dead_max_len=0)
    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", event_max_attempts=0)
    with pytest.raises(ValidationError):
        Settings(_env_file=None, db_password="pw", event_consumer_block_ms=2000)
