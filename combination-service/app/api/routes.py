from fastapi import APIRouter

from app.core.config import settings
from app.schemas import CombinationHealthResponse

router = APIRouter(prefix="/api/combinations", tags=["combinations"])


@router.get("/health", response_model=CombinationHealthResponse)
async def combination_health() -> CombinationHealthResponse:
    """API-CMB 도메인 헬스 체크 엔드포인트."""
    return CombinationHealthResponse(
        status="UP",
        service=settings.app_name,
        version=settings.app_version,
        model=settings.openai_model,
        image_model=settings.cloudflare_image_model,
        whisper_model=settings.whisper_model_size,
    )
