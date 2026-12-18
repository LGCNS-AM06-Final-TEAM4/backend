import httpx

from app.core.config import settings


class CloudflareImageClient:
    """Cloudflare Workers AI (FLUX.1 [schnell]) 비동기 이미지 생성 클라이언트 골격."""

    def __init__(
        self,
        account_id: str | None = None,
        api_token: str | None = None,
        model: str | None = None,
        timeout_seconds: float = 30.0,
    ) -> None:
        self._account_id = account_id if account_id is not None else settings.cloudflare_account_id
        self._api_token = api_token if api_token is not None else settings.cloudflare_api_token
        self._model = model or settings.cloudflare_image_model
        self._timeout = timeout_seconds

    @property
    def endpoint(self) -> str:
        if not self._account_id:
            raise RuntimeError("CLOUDFLARE_ACCOUNT_ID is not configured")
        return (
            f"https://api.cloudflare.com/client/v4/accounts/{self._account_id}"
            f"/ai/run/{self._model}"
        )

    async def generate_image(self, prompt: str, num_steps: int = 4) -> bytes:
        if not self._api_token:
            raise RuntimeError("CLOUDFLARE_API_TOKEN is not configured")
        headers = {"Authorization": f"Bearer {self._api_token}"}
        payload = {"prompt": prompt, "num_steps": num_steps}
        async with httpx.AsyncClient(timeout=self._timeout) as client:
            response = await client.post(self.endpoint, headers=headers, json=payload)
            response.raise_for_status()
            return response.content
