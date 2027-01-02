import asyncio
import logging
import time
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, Response
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.api import event_cards, shopping, voice
from app.api.combination_details import router as combination_details_router
from app.api.combination_generation import router as combination_generation_router
from app.api.combination_items import router as combination_items_router
from app.api.combination_save import internal_router as combination_internal_save_router
from app.api.combination_save import router as combination_save_router
from app.api.common import RequestBodySizeLimitMiddleware, failure, install
from app.api.generation_jobs import install_generation_jobs
from app.api.routes import router as combinations_router
from app.core.cloud_discovery import EurekaClient, settings_with_config
from app.core.config import Settings, get_settings
from app.core.metrics import metrics_response, record_http_request
from app.core.tracing import TraceMiddleware, setup_logging
from app.data_pipeline.ingredient_aliases import dictionary_path, entries
from app.schemas import HealthResponse
from app.schemas.openapi import OPENAPI_DESCRIPTION, OPENAPI_TAGS, install_openapi
from app.services.card_images import CardImages
from app.services.card_texts import CardTexts
from app.services.combination_detail import DetailAssemblyError
from app.services.combination_editor import CombinationError
from app.services.event_consumer import consume_catalog_events
from app.services.event_publisher import publish_combination_outbox
from app.services.event_runtime import EventRuntime
from app.services.generation_download import start_download
from app.services.generation_sources import recipe_inputs
from app.services.ready_meals import CurrentProducts
from app.services.withdrawal_consumer import consume_withdrawal_events

APP_VERSION = str(Settings.model_fields["app_version"].default)
log = logging.getLogger(__name__)


class PrometheusMetricsMiddleware:
    """Pure ASGI request metrics middleware (avoids BaseHTTPMiddleware body/stream side effects)."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        start = time.perf_counter()
        started = False

        def record(status: int) -> None:
            path = getattr(scope.get("route"), "path", "unmatched")
            record_http_request(scope.get("method", ""), path, status, time.perf_counter() - start)

        async def capture_send(message: Message) -> None:
            nonlocal started
            if message["type"] == "http.response.start" and not started:
                # BackgroundTasks run after the response and must not inflate HTTP latency.
                started = True
                record(message["status"])
            await send(message)

        try:
            await self.app(scope, receive, capture_send)
        finally:
            if not started:
                record(500)


def create_app(app_settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app_instance: FastAPI) -> AsyncIterator[None]:
        setup_logging()
        settings = app_settings or get_settings()
        if app_settings is None:
            settings = await asyncio.to_thread(settings_with_config, settings)
            app_instance.state.settings = settings
            app_instance.state.combination_settings = settings
        try:
            entries()
        except (OSError, ValueError) as error:
            raise RuntimeError(
                f"Ingredient dictionary load failed at {dictionary_path()}: {error}. "
                "Check the packaged data or INGREDIENT_SYNONYMS_PATH/COMBINATION_DATA_ROOT."
            ) from error
        download_task = await start_download(settings)
        eureka = EurekaClient(settings)
        eureka.start()
        publisher_task = asyncio.create_task(
            publish_combination_outbox(settings), name="combination-outbox-publisher"
        )
        consumer_task = (
            asyncio.create_task(consume_catalog_events(settings), name="evt006-catalog-consumer")
            if settings.should_start_event_consumer
            else None
        )
        withdrawal_task = (
            asyncio.create_task(
                consume_withdrawal_events(settings), name="evt001-withdrawal-consumer"
            )
            if settings.should_start_withdrawal_consumer
            else None
        )
        app_instance.state.event_consumer_task = consumer_task
        app_instance.state.event_consumer_error = None
        app_instance.state.withdrawal_consumer_task = withdrawal_task
        app_instance.state.withdrawal_consumer_error = None
        observed_errors: set[int] = set()

        def _record_background_failure(task_name: str, exc: BaseException) -> None:
            if id(exc) in observed_errors:
                return
            observed_errors.add(id(exc))
            if task_name == "evt006-catalog-consumer":
                app_instance.state.event_consumer_error = exc
            elif task_name == "evt001-withdrawal-consumer":
                app_instance.state.withdrawal_consumer_error = exc
            log.error(
                "Background task %s terminated unexpectedly: %s",
                task_name,
                type(exc).__name__,
                exc_info=exc,
            )

        def _on_task_done(task: asyncio.Task[None]) -> None:
            if task.cancelled():
                return
            exc = task.exception()
            if exc is not None:
                _record_background_failure(task.get_name(), exc)

        background_tasks = [
            task
            for task in (download_task, publisher_task, consumer_task, withdrawal_task)
            if task is not None
        ]
        for task in background_tasks:
            task.add_done_callback(_on_task_done)
        try:
            yield
        finally:
            for task in background_tasks:
                task.cancel()
            await eureka.stop()
            results = await asyncio.gather(*background_tasks, return_exceptions=True)
            for task, result in zip(background_tasks, results, strict=True):
                if isinstance(result, BaseException) and not isinstance(
                    result, asyncio.CancelledError
                ):
                    _record_background_failure(task.get_name(), result)
            app_instance.state.event_consumer_task = None
            app_instance.state.withdrawal_consumer_task = None
            engine = getattr(app_instance.state, "engine", None)
            if engine is not None:
                engine.dispose()
                app_instance.state.engine = None

    app = FastAPI(
        title="Yorijori Combination Service",
        version=app_settings.app_version if app_settings is not None else APP_VERSION,
        description=OPENAPI_DESCRIPTION,
        openapi_tags=OPENAPI_TAGS,
        lifespan=lifespan,
    )
    app.state.settings = app_settings
    app.state.combination_settings = app_settings
    app.state.shopping_jobs = EventRuntime(
        lambda: recipe_inputs(app_settings or get_settings()),
        lambda: CardImages(app.state.settings or get_settings()),
        lambda: CurrentProducts(app.state.settings or get_settings()),
        lambda: CardTexts(app.state.settings or get_settings()),
    )

    @app.exception_handler(CombinationError)
    async def combination_error(_: Request, exc: CombinationError):
        return failure(exc.status, exc.code)

    @app.exception_handler(DetailAssemblyError)
    async def detail_error(_: Request, exc: DetailAssemblyError):
        return failure(409, exc.code)

    app.add_middleware(
        RequestBodySizeLimitMiddleware,
        get_limit=lambda: (app.state.settings or get_settings()).max_request_body_bytes,
    )
    app.add_middleware(PrometheusMetricsMiddleware)

    app.add_middleware(TraceMiddleware)  # Added last, so it runs first.

    @app.get(
        "/health",
        response_model=HealthResponse,
        tags=["Health"],
        summary="서비스 기본 헬스 체크",
    )
    async def health() -> HealthResponse:
        current_settings = app_settings or get_settings()
        return HealthResponse(status="UP", service=current_settings.app_name)

    @app.get(
        "/actuator/health",
        response_model=HealthResponse,
        tags=["Health"],
        summary="Actuator 호환 헬스 체크",
    )
    async def actuator_health() -> HealthResponse:
        current_settings = app_settings or get_settings()
        return HealthResponse(status="UP", service=current_settings.app_name)

    @app.get("/metrics", include_in_schema=False)
    async def metrics() -> Response:
        return metrics_response()

    install(app)
    app.include_router(shopping.router)
    app.include_router(event_cards.router)
    app.include_router(voice.router)
    app.include_router(combinations_router)
    app.include_router(combination_details_router)
    app.include_router(combination_items_router)
    app.include_router(combination_save_router)
    app.include_router(combination_internal_save_router)
    app.include_router(combination_generation_router)
    install_generation_jobs(app)
    install_openapi(app)
    return app


app = create_app()
