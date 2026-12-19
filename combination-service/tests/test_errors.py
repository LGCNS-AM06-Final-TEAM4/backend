import pytest
from fastapi import FastAPI, HTTPException
from httpx import ASGITransport, AsyncClient, Response

from app.core.errors import register_exception_handlers
from app.main import create_app


def _app_with_failing_routes() -> FastAPI:
    app = FastAPI()
    register_exception_handlers(app)

    @app.get("/items/{item_id}")
    async def item(item_id: int) -> int:
        return item_id

    @app.get("/forbidden")
    async def forbidden() -> None:
        raise HTTPException(status_code=403, detail="internal detail")

    @app.get("/crash")
    async def crash() -> None:
        raise RuntimeError("db password")

    return app


async def _get(app: FastAPI, path: str) -> Response:
    transport = ASGITransport(app=app, raise_app_exceptions=False)
    async with AsyncClient(transport=transport, base_url="http://test") as client:
        return await client.get(path)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("path", "status", "code"),
    [
        ("/items/not-a-number", 400, "COMMON_400"),
        ("/forbidden", 403, "COMMON_403"),
        ("/missing", 404, "COMMON_404"),
        ("/crash", 500, "COMMON_500"),
    ],
)
async def test_errors_use_common_format(path: str, status: int, code: str) -> None:
    response = await _get(_app_with_failing_routes(), path)

    assert response.status_code == status
    body = response.json()
    assert set(body) == {"success", "data", "error"}
    assert body["success"] is False
    assert body["data"] is None
    assert set(body["error"]) == {"code", "message"}
    assert body["error"]["code"] == code
    assert "db password" not in response.text
    assert "internal detail" not in response.text


@pytest.mark.asyncio
async def test_service_app_uses_common_error_format() -> None:
    response = await _get(create_app(), "/api/v1/combinations/missing/path")

    assert response.status_code == 404
    assert response.json()["error"]["code"] == "COMMON_404"
