from openai import AsyncOpenAI

from app.core.config import settings


class OpenAILLMClient:
    """OpenAI GPT-5.4 비동기 호출 래퍼 골격."""

    def __init__(
        self,
        api_key: str | None = None,
        model: str | None = None,
    ) -> None:
        self._api_key = api_key if api_key is not None else settings.openai_api_key
        self._model = model or settings.openai_model
        self._client: AsyncOpenAI | None = None

    @property
    def model(self) -> str:
        return self._model

    def _get_client(self) -> AsyncOpenAI:
        if not self._api_key:
            raise RuntimeError("OPENAI_API_KEY is not configured")
        if self._client is None:
            self._client = AsyncOpenAI(api_key=self._api_key)
        return self._client

    async def generate_text(self, prompt: str, system_prompt: str = "") -> str:
        client = self._get_client()
        response = await client.responses.create(
            model=self._model,
            instructions=system_prompt or None,
            input=prompt,
        )
        return response.output_text
