import asyncio
import time
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.exc import SQLAlchemyError

from app.api.combination_details import router as combination_details_router
from app.api.combination_generation import router as combination_generation_router
from app.api.routes import router as combinations_router
from app.core.config import Settings, get_settings
from app.core.database import make_session_local
from app.core.metrics import metrics_response, record_http_request
from app.core.migrations import apply_postgres_migrations
from app.data_pipeline.ingredient_aliases import dictionary_path, entries
from app.schemas import HealthResponse
from app.services.combination_detail import DetailAssemblyError
from app.services.combination_editor import CombinationError
from app.services.event_publisher import publish_combination_outbox

APP_VERSION = str(Settings.model_fields["app_version"].default)

ERROR_MESSAGES = {
    "UNAUTHORIZED": "로그인이 필요합니다.",
    "FORBIDDEN": "다른 사용자의 조합에는 접근할 수 없습니다.",
    "PRECONDITION_REQUIRED": "현재 조합 버전을 확인한 뒤 다시 시도해 주세요.",
    "VERSION_CONFLICT": "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요.",
    "INVALID_SLIDER_LEVEL": "슬라이더 범위를 벗어난 단계입니다.",
    "VALIDATION_ERROR": "입력값을 확인해 주세요.",
    "COMBINATION_NOT_FOUND": "조합을 찾을 수 없습니다.",
    "COMBINATION_GENERATION_CONFLICT": "같은 생성 요청이 다른 내용으로 이미 접수되었습니다.",
    "RECOMMENDATION_GENERATION_FAILED": "추천 이유를 생성하지 못했어요. 다시 시도해 주세요.",
    "CURRENT_PRODUCT_UNAVAILABLE": "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
    "SERVICE_UNAVAILABLE": "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
    "MAIN_COMPOSITION_INVALID": "메인 조합이 올바르지 않습니다.",
    "SIDE_CANDIDATES_INSUFFICIENT": "추천할 수 있는 간식 또는 음료가 부족합니다.",
}


def create_app(app_settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        settings = app_settings or get_settings()
        try:
            entries()
        except (OSError, ValueError) as error:
            raise RuntimeError(
                f'Ingredient dictionary load failed at {dictionary_path()}: {error}. '
                'Check the packaged data or INGREDIENT_SYNONYMS_PATH/COMBINATION_DATA_ROOT.'
            ) from error
        if isinstance(settings, Settings):
            try:
                apply_postgres_migrations(make_session_local(settings).bind)
            except SQLAlchemyError as error:
                raise RuntimeError("Combination database migration failed") from error
        publisher_task = asyncio.create_task(publish_combination_outbox(settings))
        try:
            yield
        finally:
            publisher_task.cancel()
            await asyncio.gather(publisher_task, return_exceptions=True)

    version = app_settings.app_version if app_settings is not None else APP_VERSION
    app = FastAPI(
        title="Yorijori Combination Service",
        version=version,
        lifespan=lifespan,
    )
    app.state.combination_settings = app_settings

    def failure(status: int, code: str):
        return JSONResponse(status_code=status, content={
            "success": False, "data": None,
            "error": {"code": code, "message": ERROR_MESSAGES.get(
                code, "요청을 처리하지 못했어요. 잠시 후 다시 시도해 주세요."
            )},
        })

    @app.exception_handler(CombinationError)
    async def combination_error(_: Request, exc: CombinationError):
        return failure(exc.status, exc.code)

    @app.exception_handler(DetailAssemblyError)
    async def detail_error(_: Request, exc: DetailAssemblyError):
        return failure(409, exc.code)

    @app.exception_handler(RequestValidationError)
    async def validation_error(_: Request, exc: RequestValidationError):
        return failure(400, "VALIDATION_ERROR")

    @app.exception_handler(SQLAlchemyError)
    async def database_error(_: Request, exc: SQLAlchemyError):
        # Do not expose SQL parameters or connection credentials.
        return failure(503, "SERVICE_UNAVAILABLE")

    @app.middleware("http")
    async def prometheus_metrics_middleware(
        request: Request,
        call_next: Callable[[Request], Awaitable[Response]],
    ) -> Response:
        start = time.perf_counter()
        response = await call_next(request)
        duration = time.perf_counter() - start
        route = request.scope.get("route")
        path = getattr(route, "path", "unmatched")
        record_http_request(request.method, path, response.status_code, duration)
        return response

    @app.get("/health", response_model=HealthResponse, tags=["health"])
    async def health() -> HealthResponse:
        current_settings = app_settings or get_settings()
        return HealthResponse(status="UP", service=current_settings.app_name)

    @app.get("/actuator/health", response_model=HealthResponse, tags=["health"])
    async def actuator_health() -> HealthResponse:
        current_settings = app_settings or get_settings()
        return HealthResponse(status="UP", service=current_settings.app_name)

    @app.get("/metrics", include_in_schema=False)
    async def metrics() -> Response:
        return metrics_response()

    app.include_router(combinations_router)
    app.include_router(combination_details_router)
    app.include_router(combination_generation_router)
    return app


app = create_app()
