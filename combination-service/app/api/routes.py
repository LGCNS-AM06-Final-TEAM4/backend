from fastapi import APIRouter

from app.core.config import get_settings
from app.schemas import CombinationHealthResponse

router = APIRouter(prefix="/api/v1/combinations", tags=["Combinations"])


@router.get(
    "/health",
    response_model=CombinationHealthResponse,
    summary="Combination Service 도메인 헬스 체크",
)
async def combination_health() -> CombinationHealthResponse:
    """API-CMB 도메인 헬스 체크 엔드포인트."""
    settings = get_settings()
    return CombinationHealthResponse(
        status="UP",
        service=settings.app_name,
        version=settings.app_version,
        model=settings.openai_model,
        image_model=settings.cloudflare_image_model,
        whisper_model=settings.whisper_model_size,
        stt_backend=settings.stt_backend,
        stt_model=settings.resolved_stt_model,
        stt_postprocess_enabled=settings.stt_postprocess_enabled,
    )
