import time
from collections.abc import Awaitable, Callable

from fastapi import FastAPI, Request, Response

from app.api.routes import router as combinations_router
from app.core.config import settings
from app.core.metrics import metrics_response, record_http_request
from app.schemas import HealthResponse


def create_app() -> FastAPI:
    app = FastAPI(
        title="Yorijori Combination Service",
        version=settings.app_version,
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
        return HealthResponse(status="UP", service=settings.app_name)

    @app.get("/actuator/health", response_model=HealthResponse, tags=["health"])
    async def actuator_health() -> HealthResponse:
        return HealthResponse(status="UP", service=settings.app_name)

    @app.get("/metrics", include_in_schema=False)
    async def metrics() -> Response:
        return metrics_response()

    app.include_router(combinations_router)
    return app


app = create_app()
