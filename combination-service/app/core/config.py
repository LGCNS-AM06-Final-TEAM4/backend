from functools import lru_cache
from typing import Literal
from urllib.parse import quote, urlsplit

from pydantic import AliasChoices, Field, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

from app.services.quantity_policy import DEFAULT_POLICY, POLICIES


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    stt_timeout_seconds: float = Field(default=30, gt=0, le=120)
    stt_enabled: bool = False
    stt_backend: Literal["openai", "local"] = "openai"
    openai_stt_model: str = "gpt-4o-mini-transcribe"
    stt_postprocess_enabled: bool = True
    openai_stt_postprocess_model: str = ""
    stt_postprocess_timeout_seconds: float = Field(default=3.5, gt=0, le=120, allow_inf_nan=False)
    stt_max_concurrent: int = Field(default=8, ge=1)
    internal_key: str = Field(
        default="", repr=False, validation_alias=AliasChoices("INTERNAL_API_KEY", "internal_key")
    )
    extract_input_usd_per_million: float | None = Field(None, ge=0, allow_inf_nan=False)
    extract_output_usd_per_million: float | None = Field(None, ge=0, allow_inf_nan=False)
    household_write_url: str | None = None
    household_read_url: str | None = None
    trust_gateway: bool = False
    app_name: str = "combination-service"
    app_version: str = "0.1.0"
    app_env: str = "local"
    server_port: int = 8085
    config_server_uri: str = ""
    config_server_fail_fast: bool = False
    spring_profiles_active: str = "dev"
    eureka_client_enabled: bool = False
    eureka_uri: str = ""
    eureka_instance_hostname: str = ""
    eureka_instance_ip: str = ""
    eureka_lease_renewal_seconds: int = Field(default=30, ge=5, le=300)
    eureka_lease_expiration_seconds: int = Field(default=90, ge=30, le=180)
    catalog_service_url: str = "http://catalog-service:8082"
    order_service_url: str = ""
    preference_service_url: str = ""
    order_save_pending_seconds: int = Field(default=30, ge=0)
    # Local only: accept CMB-010 with fictional recipes and products. Keep off when deployed.
    generation_sample_data: bool = False
    # Private recipe file for real generation (docs/generation-data.md). Used before the samples.
    generation_data_path: str = ""
    # When a bucket is set, the API and the worker copy the file from S3 to the path above (generation_download.py).
    generation_data_bucket: str = ""
    generation_data_key: str = ""
    generation_data_sha256: str = ""
    # Experiments only: the service uses the default (docs/quantity-policy.md).
    generation_quantity_policy: str = DEFAULT_POLICY

    db_host: str = "localhost"
    db_port: int = 5432
    db_name: str = "yorijori"
    db_schema: str = "combination"
    db_username: str = "combination_svc"
    db_password: str = Field(..., min_length=1)

    redis_host: str = "localhost"
    redis_port: int = 6379
    redis_ssl: bool = False
    redis_password: str | None = None
    redis_url: str | None = None
    event_outbox_stream: str = "combination-events"
    event_outbox_event_type: str = "CombinationSaveRequested"
    event_outbox_poll_seconds: float = 1.0
    utterance_cleanup_interval_seconds: float = Field(default=3600, gt=0)
    event_consumer_enabled: bool | None = None
    event_catalog_stream: str = "catalog-events"
    event_catalog_event_type: str = "ProductChanged"
    event_withdrawal_consumer_enabled: bool | None = None
    event_withdrawal_stream: str = "identity-events"
    event_withdrawal_event_type: str = "UserWithdrawn"
    event_withdrawal_ignored_types: str = "ProfileChanged"
    event_withdrawal_result_stream: str = "withdrawal-results"
    event_withdrawal_result_event_type: str = "WithdrawalProcessed"
    event_consumer_group: str = "combination-service"
    event_dead_max_len: int = Field(default=1000, ge=1)
    event_max_attempts: int = Field(default=5, ge=1)
    event_retry_delay_seconds: float = Field(default=3.0, gt=0)
    event_claim_idle_ms: int = Field(default=3000, ge=1)
    event_unknown_hold_seconds: float = Field(default=1800.0, gt=0)
    event_consumer_block_ms: int = Field(default=1000, ge=1, lt=2000)
    event_consumer_batch_size: int = Field(default=10, ge=1, le=100)
    event_ignored_types: str = ""

    llm_mode: Literal["mock", "live"] = "mock"
    openai_api_key: str = ""
    openai_model: str = "gpt-5.4-mini"
    openai_extract_model: str | None = None
    openai_concept_model: str | None = None
    openai_recommendation_model: str | None = None
    openai_timeout_seconds: float = Field(default=60.0, gt=0, le=180)
    openai_max_output_tokens: int = Field(default=4000, ge=256, le=16000)

    cloudflare_account_id: str = ""
    cloudflare_api_token: str = ""
    cloudflare_image_model: str = "@cf/black-forest-labs/flux-1-schnell"
    cloudflare_daily_limit: int = Field(default=10, ge=0)
    gpu_api_key: str = Field(default="", repr=False)
    gpu_base_url: str = ""
    gpu_daily_limit: int = Field(default=50, ge=0, le=100)
    # Asked from left to right until one makes the image.
    image_providers: str = "cloudflare,gpu"
    image_timeout_seconds: float = Field(default=40, gt=0, le=60)

    # Names set by infra/aws/base/image_upload.tf.
    aws_default_region: str = "ap-northeast-2"
    s3_image_bucket: str = ""
    s3_image_prefix: str = "images/combination/dev/"
    s3_expected_bucket_owner: str = ""
    s3_image_public_base_url: str = ""

    whisper_model_size: str = "medium"
    whisper_device: str = "cpu"
    whisper_compute_type: str = "int8"

    @field_validator("stt_backend", mode="before")
    @classmethod
    def normalize_stt_backend(cls, value: object) -> object:
        if isinstance(value, str):
            return value.strip().lower()
        return value

    @field_validator("generation_quantity_policy")
    @classmethod
    def known_quantity_policy(cls, value: str) -> str:
        if value not in POLICIES:
            raise ValueError("GENERATION_QUANTITY_POLICY must be one of " + ", ".join(POLICIES))
        return value

    @field_validator("image_providers")
    @classmethod
    def known_image_providers(cls, value: str) -> str:
        if not {name.strip() for name in value.split(",")} <= {"cloudflare", "gpu"}:
            raise ValueError("IMAGE_PROVIDERS may list cloudflare and gpu")
        return value

    @model_validator(mode="after")
    def validate_eureka_settings(self) -> "Settings":
        if self.eureka_client_enabled:
            uri = urlsplit(self.eureka_uri)
            if uri.scheme not in ("http", "https") or not uri.hostname:
                raise ValueError("EUREKA_URI must be an HTTP URL when Eureka is enabled")
            if self.eureka_lease_expiration_seconds <= self.eureka_lease_renewal_seconds:
                raise ValueError("Eureka lease expiration must exceed the renewal interval")
        return self

    @model_validator(mode="after")
    def validate_live_llm_credentials(self) -> "Settings":
        if self.llm_mode == "live":
            api_key = self.openai_api_key.strip()
            if not api_key or api_key.startswith("replace-with-"):
                raise ValueError(
                    "OPENAI_API_KEY must be configured with a valid key when LLM_MODE=live"
                )
        return self

    @property
    def image_provider_order(self) -> list[str]:
        return [name.strip() for name in self.image_providers.split(",")]

    @property
    def resolved_extract_model(self) -> str:
        return (self.openai_extract_model or "").strip() or self.openai_model

    @property
    def resolved_concept_model(self) -> str:
        return (self.openai_concept_model or "").strip() or self.openai_model

    @property
    def resolved_recommendation_model(self) -> str:
        return (self.openai_recommendation_model or "").strip() or self.openai_model

    @property
    def resolved_stt_postprocess_model(self) -> str:
        return (self.openai_stt_postprocess_model or "").strip() or self.openai_model

    @property
    def resolved_stt_model(self) -> str:
        if self.stt_backend == "openai":
            return (self.openai_stt_model or "").strip() or "gpt-4o-mini-transcribe"
        return self.whisper_model_size

    @property
    def database_url(self) -> str:
        user = quote(self.db_username, safe="")
        password = quote(self.db_password, safe="")
        return (
            f"postgresql+psycopg://{user}:{password}@{self.db_host}:{self.db_port}/{self.db_name}"
        )

    @property
    def _has_explicit_redis_config(self) -> bool:
        return bool(
            self.redis_url
            or self.redis_password
            or self.redis_ssl
            or self.redis_host != "localhost"
            or self.redis_port != 6379
        )

    @property
    def should_start_event_consumer(self) -> bool:
        if self.event_consumer_enabled is not None:
            return self.event_consumer_enabled
        return self._has_explicit_redis_config

    @property
    def should_start_withdrawal_consumer(self) -> bool:
        if self.event_withdrawal_consumer_enabled is not None:
            return self.event_withdrawal_consumer_enabled
        if self.event_consumer_enabled is not None:
            return self.event_consumer_enabled
        return self._has_explicit_redis_config

    @property
    def event_dead_stream(self) -> str:
        return f"{self.event_catalog_stream}:{self.event_consumer_group}:dead"

    @property
    def event_ignored_type_set(self) -> frozenset[str]:
        return frozenset(
            part.strip() for part in self.event_ignored_types.split(",") if part.strip()
        )

    @property
    def event_withdrawal_dead_stream(self) -> str:
        return f"{self.event_withdrawal_stream}:{self.event_consumer_group}:dead"

    @property
    def event_withdrawal_ignored_type_set(self) -> frozenset[str]:
        return frozenset(
            part.strip()
            for part in self.event_withdrawal_ignored_types.split(",")
            if part.strip()
        )

    @property
    def resolved_redis_url(self) -> str:
        if self.redis_url:
            if not self.redis_url.startswith(("redis://", "rediss://")):
                raise ValueError("REDIS_URL must start with redis:// or rediss://")
            return self.redis_url
        scheme = "rediss" if self.redis_ssl else "redis"
        if self.redis_password:
            encoded_pw = quote(self.redis_password, safe="")
            return f"{scheme}://:{encoded_pw}@{self.redis_host}:{self.redis_port}/0"
        return f"{scheme}://{self.redis_host}:{self.redis_port}/0"


@lru_cache
def get_settings() -> Settings:
    return Settings()
