from functools import lru_cache
from urllib.parse import quote_plus

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_name: str = "combination-service"
    app_version: str = "0.1.0"
    app_env: str = "local"
    server_port: int = 8085

    db_host: str = "localhost"
    db_port: int = 5432
    db_name: str = "yorijori"
    db_schema: str = "combination"
    db_username: str = "combination_svc"
    db_password: str = "combination_local_pw"

    redis_host: str = "localhost"
    redis_port: int = 6379
    redis_ssl: bool = False
    redis_url: str | None = None

    openai_api_key: str = ""
    openai_model: str = "gpt-5.4"

    cloudflare_account_id: str = ""
    cloudflare_api_token: str = ""
    cloudflare_image_model: str = "@cf/black-forest-labs/flux-1-schnell"

    whisper_model_size: str = "medium"
    whisper_device: str = "cpu"
    whisper_compute_type: str = "int8"

    @property
    def database_url(self) -> str:
        user = quote_plus(self.db_username)
        password = quote_plus(self.db_password)
        return f"postgresql+psycopg://{user}:{password}@{self.db_host}:{self.db_port}/{self.db_name}"

    @property
    def resolved_redis_url(self) -> str:
        if self.redis_url:
            if not self.redis_url.startswith(("redis://", "rediss://")):
                raise ValueError("REDIS_URL must start with redis:// or rediss://")
            return self.redis_url
        scheme = "rediss" if self.redis_ssl else "redis"
        return f"{scheme}://{self.redis_host}:{self.redis_port}/0"


@lru_cache
def get_settings() -> Settings:
    return Settings()


settings = get_settings()
