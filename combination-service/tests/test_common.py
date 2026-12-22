from typing import Annotated

import pytest
from fastapi import Depends
from fastapi.testclient import TestClient

from app.api.common import ok, owner
from app.core.config import Settings
from app.main import create_app


def client(trusted):
    app = create_app(Settings(_env_file=None, db_password="test", trust_gateway=trusted))

    @app.get("/check")
    def check(user: Annotated[str, Depends(owner)]):
        return ok(user)

    return TestClient(app)


@pytest.mark.parametrize(
    "trusted,headers",
    [
        (False, {"X-User-Id": "attacker"}),
        (True, {}),
        (True, [("X-User-Id", "a"), ("X-User-Id", "b")]),
    ],
)
def test_untrusted(trusted, headers):
    result = client(trusted).get("/check", headers=headers)
    assert result.status_code == 401
    assert result.json()["error"]["code"] == "UNAUTHORIZED"


def test_trusted():
    c = client(True)
    assert c.get("/check", headers={"X-User-Id": "user-1"}).json() == {
        "success": True,
        "data": "user-1",
        "error": None,
    }
    assert c.get("/missing").json()["error"]["code"] == "ENDPOINT_NOT_FOUND"
    assert c.post("/check").json()["error"]["code"] == "METHOD_NOT_ALLOWED"
