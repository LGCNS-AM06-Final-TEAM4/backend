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
from app.core.metrics import metrics_response, record_http_request
from app.data_pipeline.ingredient_aliases import dictionary_path, entries
from app.schemas import HealthResponse
from app.services.combination_detail import DetailAssemblyError
from app.services.combination_editor import CombinationError
from app.services.event_publisher import publish_combination_outbox

APP_VERSION = str(Settings.model_fields["app_version"].default)


def create_app(app_settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        if app_settings is None:
            get_settings()
        try:
            entries()
        except (OSError, ValueError) as error:
            raise RuntimeError(
                f'Ingredient dictionary load failed at {dictionary_path()}: {error}. '
                'Check the packaged data or INGREDIENT_SYNONYMS_PATH/COMBINATION_DATA_ROOT.'
            ) from error
        publisher_task = asyncio.create_task(
            publish_combination_outbox(app_settings or get_settings())
        )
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
            "error": {"code": code, "message": code.replace("_", " ").lower()},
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
