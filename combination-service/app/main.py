import time
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, Response

from app.api import event_cards, shopping, voice
from app.api.common import install
from app.api.routes import router as combinations_router
from app.core.config import Settings, get_settings
from app.core.metrics import metrics_response, record_http_request
from app.data_pipeline.ingredient_aliases import dictionary_path, entries
from app.schemas import HealthResponse
from app.services.event_runtime import EventRuntime

APP_VERSION = str(Settings.model_fields["app_version"].default)


def create_app(app_settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app_instance: FastAPI) -> AsyncIterator[None]:
        if app_settings is None:
            get_settings()
        try:
            entries()
        except (OSError, ValueError) as error:
            raise RuntimeError(
                f"Ingredient dictionary load failed at {dictionary_path()}: {error}. "
                "Check the packaged data or INGREDIENT_SYNONYMS_PATH/COMBINATION_DATA_ROOT."
            ) from error
        try:
            yield
        finally:
            engine = getattr(app_instance.state, "engine", None)
            if engine is not None:
                engine.dispose()
                app_instance.state.engine = None

    version = app_settings.app_version if app_settings is not None else APP_VERSION
    app = FastAPI(
        title="Yorijori Combination Service",
        version=version,
        lifespan=lifespan,
    )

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

    app.state.settings = app_settings
    app.state.shopping_jobs = EventRuntime()
    install(app)
    app.include_router(shopping.router)
    app.include_router(event_cards.router)
    app.include_router(voice.router)
    app.include_router(combinations_router)
    return app


app = create_app()
