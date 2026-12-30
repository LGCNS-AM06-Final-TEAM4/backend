"""OpenAPI/Swagger contract and 3.11.3 runtime regression tests for combination-service."""

from __future__ import annotations

import asyncio
import re
from copy import deepcopy
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy.orm import Session

from app.api.combination_details import DetailEnvelope, UpdateEnvelope
from app.api.voice import VoiceResponse
from app.core.config import Settings
from app.core.database import get_db
from app.main import create_app
from app.schemas.openapi import (
    AcceptedJobEnvelope,
    AddableProductsEnvelope,
    AlternativesEnvelope,
    CombinationSaveEnvelope,
    CombinationSnapshotEnvelope,
    ErrorResponse,
    EventCardsEnvelope,
    GenerationJobStatusEnvelope,
    ItemEditEnvelope,
    ShoppingRequestEnvelope,
)
from app.services.combination_editor import store_completed_combination
from app.services.generation_samples import create_candidates
from app.services.job_worker import run_one
from tests.test_combination_items import make_shop
from tests.test_generation_input import flow  # noqa: F401

GATEWAY_PUBLIC_PREFIXES = ("/api/v1/ai-shopping/", "/api/v1/combinations")

EXPECTED_HEADER_CONTRACTS: dict[tuple[str, str], dict[str, bool]] = {
    ("patch", "/api/v1/ai-shopping/requests/{requestId}/conditions"): {
        "Idempotency-Key": False,
    },
    ("post", "/api/v1/ai-shopping/requests/{requestId}/event-cards"): {
        "Idempotency-Key": True,
    },
    ("post", "/api/v1/combinations"): {
        "Idempotency-Key": True,
    },
    ("patch", "/api/v1/combinations/{combinationId}"): {
        "If-Match": True,
    },
    ("put", "/api/v1/combinations/{combinationId}/items/{itemId}/product"): {
        "If-Match": True,
    },
    ("post", "/api/v1/combinations/{combinationId}/items"): {
        "If-Match": True,
    },
    ("patch", "/api/v1/combinations/{combinationId}/items/{itemId}"): {
        "If-Match": True,
    },
    ("put", "/api/v1/combinations/{combinationId}/saved"): {
        "Idempotency-Key": True,
        "If-Match": True,
    },
}

EXPECTED_JSON_EXAMPLE_ENDPOINTS: set[tuple[str, str]] = {
    ("post", "/api/v1/ai-shopping/requests"),
    ("patch", "/api/v1/ai-shopping/requests/{requestId}/conditions"),
    ("post", "/api/v1/combinations"),
    ("patch", "/api/v1/combinations/{combinationId}"),
    ("put", "/api/v1/combinations/{combinationId}/items/{itemId}/product"),
    ("post", "/api/v1/combinations/{combinationId}/items"),
    ("patch", "/api/v1/combinations/{combinationId}/items/{itemId}"),
    ("put", "/api/v1/combinations/{combinationId}/saved"),
}

INTERNAL_ENDPOINTS: set[tuple[str, str]] = {
    ("get", "/internal/v1/combinations/{combinationId}/snapshot"),
    ("post", "/internal/v1/combinations"),
}


def _simulate_gateway_for_docs(raw_spec: dict) -> dict:
    """Mirror gateway ApiDocsController.forGateway() to verify integration compatibility."""
    docs = deepcopy(raw_spec)
    paths = docs.get("paths", {})
    for path in list(paths.keys()):
        if not path.startswith("/api/"):
            del paths[path]

    def is_server_header(node: dict) -> bool:
        return node.get("in") == "header" and str(node.get("name", "")).lower() in {
            "x-user-id",
            "x-internal-key",
        }

    for path_item in paths.values():
        if isinstance(path_item.get("parameters"), list):
            path_item["parameters"] = [
                p for p in path_item["parameters"] if not is_server_header(p)
            ]
        for method, operation in path_item.items():
            if method not in {"get", "post", "put", "patch", "delete"}:
                continue
            if isinstance(operation.get("parameters"), list):
                operation["parameters"] = [
                    p for p in operation["parameters"] if not is_server_header(p)
                ]
            security = operation.setdefault("security", [])
            if not security:
                security.append({})
            for requirement in security:
                requirement["accessToken"] = []

    schemes = docs.setdefault("components", {}).setdefault("securitySchemes", {})
    for name in list(schemes.keys()):
        if is_server_header(schemes[name]):
            del schemes[name]
    schemes["accessToken"] = {
        "type": "http",
        "scheme": "bearer",
        "bearerFormat": "JWT",
    }
    docs["servers"] = [{"url": "/"}]
    return docs


@pytest.fixture
def openapi_spec() -> dict:
    app = create_app(Settings(_env_file=None, db_password="test", trust_gateway=True))
    with TestClient(app) as client:
        response = client.get("/openapi.json")
    assert response.status_code == 200
    return response.json()


def test_openapi_json_and_gateway_aggregation_compatibility(openapi_spec: dict) -> None:
    assert openapi_spec["openapi"].startswith("3.1.")
    assert openapi_spec["info"]["title"] == "Yorijori Combination Service"
    assert openapi_spec["info"]["description"]

    # Ensure no duplicate templated paths with mismatched parameter names (e.g. {job_id} vs {jobId}).
    normalized_paths = [
        re.sub(r"\{[^}]+\}", "{}", path) for path in openapi_spec["paths"]
    ]
    assert len(normalized_paths) == len(set(normalized_paths))

    # CMB-006 (GET) and CMB-007 (DELETE) share /api/v1/ai-shopping/jobs/{jobId}.
    job_path = openapi_spec["paths"]["/api/v1/ai-shopping/jobs/{jobId}"]
    assert "get" in job_path and "delete" in job_path
    assert "/api/v1/ai-shopping/jobs/{job_id}" not in openapi_spec["paths"]

    # CMB-011/012 use camelCase {combinationId} consistently with CMB-013~018.
    assert "/api/v1/combinations/{combinationId}" in openapi_spec["paths"]
    assert "/api/v1/combinations/{combination_id}" not in openapi_spec["paths"]

    # Gateway transformation keeps only public /api/** routes matching gateway predicates.
    gateway_docs = _simulate_gateway_for_docs(openapi_spec)
    assert gateway_docs["paths"]
    for path, path_item in gateway_docs["paths"].items():
        assert path.startswith("/api/")
        assert any(path.startswith(prefix) for prefix in GATEWAY_PUBLIC_PREFIXES), path
        for method, operation in path_item.items():
            if method not in {"get", "post", "put", "patch", "delete"}:
                continue
            header_names = {
                p["name"].lower()
                for p in operation.get("parameters", [])
                if p.get("in") == "header"
            }
            assert "x-user-id" not in header_names
            assert "x-internal-key" not in header_names
            assert {"accessToken": []} in operation.get("security", [])

    # Internal routes and internalKey scheme are stripped by Gateway automatically.
    assert all(not p.startswith("/internal/") for p in gateway_docs["paths"])
    assert "internalKey" not in gateway_docs["components"]["securitySchemes"]
    assert "accessToken" in gateway_docs["components"]["securitySchemes"]


def test_required_and_conditional_headers_in_openapi(openapi_spec: dict) -> None:
    for (method, path), expected_headers in EXPECTED_HEADER_CONTRACTS.items():
        operation = openapi_spec["paths"][path][method]
        header_params = {
            param["name"]: param
            for param in operation.get("parameters", [])
            if param.get("in") == "header"
        }
        for header_name, is_required in expected_headers.items():
            assert header_name in header_params, f"{method.upper()} {path} missing {header_name}"
            param = header_params[header_name]
            assert param["required"] is is_required, (method, path, header_name)
            assert param.get("description")
            if header_name == "Idempotency-Key":
                assert param["schema"]["format"] == "uuid"
            if header_name == "If-Match":
                assert param["schema"]["pattern"] == r"^[1-9][0-9]{0,17}$"

    # CMB-003 conditional Idempotency-Key description must explain confirm requirement.
    cmb003_params = {
        p["name"]: p
        for p in openapi_spec["paths"]["/api/v1/ai-shopping/requests/{requestId}/conditions"][
            "patch"
        ]["parameters"]
    }
    assert "confirm" in cmb003_params["Idempotency-Key"]["description"]
    assert "필수" in cmb003_params["Idempotency-Key"]["description"]


def test_all_responses_non_empty_error_schemas_examples_and_internal_markers(
    openapi_spec: dict,
) -> None:
    declared_tags = {tag["name"] for tag in openapi_spec.get("tags", [])}
    schemas = openapi_spec["components"]["schemas"]
    assert "ErrorResponse" in schemas
    assert "HTTPValidationError" not in schemas

    # CMB-013/014/015/016/017 and CMB-011 item schemas must expose allergyNames as string arrays.
    for schema_name in ("CombinationItem", "AlternativeCandidate", "AddableProductItem"):
        item_schema = schemas[schema_name]
        assert "allergyNames" in item_schema["properties"], schema_name
        assert "allergyNames" in item_schema.get("required", []), schema_name
        allergy_prop = item_schema["properties"]["allergyNames"]
        assert allergy_prop["type"] == "array", schema_name
        assert allergy_prop["items"]["type"] == "string", schema_name
        assert allergy_prop.get("description"), schema_name

    # Internal security scheme is declared for internal APIs.
    internal_scheme = openapi_spec["components"]["securitySchemes"]["internalKey"]
    assert internal_scheme["type"] == "apiKey"
    assert internal_scheme["in"] == "header"
    assert internal_scheme["name"] == "X-Internal-Key"

    for path, path_item in openapi_spec["paths"].items():
        for method, operation in path_item.items():
            if method not in {"get", "post", "put", "patch", "delete"}:
                continue
            assert operation.get("summary"), f"Missing summary on {method.upper()} {path}"
            assert operation.get("tags"), f"Missing tags on {method.upper()} {path}"
            assert set(operation["tags"]).issubset(declared_tags)

            responses = operation.get("responses", {})
            assert responses, f"No responses on {method.upper()} {path}"
            for status_code, response_obj in responses.items():
                if status_code == "204":
                    continue
                app_json = response_obj.get("content", {}).get("application/json", {})
                resp_schema = app_json.get("schema")
                assert resp_schema and resp_schema != {}, (
                    f"Empty response schema on {method.upper()} {path} {status_code}"
                )
                assert "$ref" in resp_schema, (
                    f"Expected $ref schema on {method.upper()} {path} {status_code}"
                )
                if status_code.startswith(("4", "5")):
                    assert resp_schema["$ref"] == "#/components/schemas/ErrorResponse", (
                        f"Unexpected error schema on {method.upper()} {path} {status_code}"
                    )

            if (method, path) in EXPECTED_JSON_EXAMPLE_ENDPOINTS:
                examples = (
                    operation.get("requestBody", {})
                    .get("content", {})
                    .get("application/json", {})
                    .get("examples", {})
                )
                assert examples, f"Missing request examples on {method.upper()} {path}"

            if (method, path) in INTERNAL_ENDPOINTS:
                assert operation["tags"] == ["Internal Combinations"]
                assert operation.get("security") == [{"internalKey": []}]
                assert "내부" in operation["summary"]
            elif path.startswith("/api/"):
                assert not operation.get("security"), (
                    f"Public route should rely on Gateway accessToken injection: {path}"
                )
                if path != "/api/v1/combinations/health":
                    error_codes = [c for c in responses if c.startswith(("4", "5"))]
                    assert "401" in error_codes, f"Missing 401 doc on {method.upper()} {path}"


def test_stt_openapi_multipart_upload_and_runtime_compatibility(
    openapi_spec: dict, shopping, monkeypatch
) -> None:
    stt_op = openapi_spec["paths"]["/api/v1/ai-shopping/transcriptions"]["post"]
    content = stt_op["requestBody"]["content"]
    # multipart/form-data must be listed first so Swagger UI defaults to the file upload picker.
    assert next(iter(content.keys())) == "multipart/form-data"
    form_schema = content["multipart/form-data"]["schema"]
    assert form_schema["type"] == "object"
    assert "file" in form_schema["required"]
    assert form_schema["properties"]["file"]["type"] == "string"
    assert form_schema["properties"]["file"]["format"] == "binary"
    assert "audio/wav" in content

    for code in ("400", "401", "413", "415", "502", "503", "504"):
        assert (
            stt_op["responses"][code]["content"]["application/json"]["schema"]["$ref"]
            == "#/components/schemas/ErrorResponse"
        )

    # Verify runtime multipart and raw audio uploads still work identically.
    client, _ = shopping
    monkeypatch.setattr("app.api.voice.transcribe", lambda audio, cfg: "집들이 4명 파스타")
    multipart_resp = client.post(
        "/api/v1/ai-shopping/transcriptions",
        files={"file": ("sample.wav", b"RIFF-fake-wav", "audio/wav")},
    )
    assert multipart_resp.status_code == 200
    VoiceResponse.model_validate(multipart_resp.json())

    raw_resp = client.post(
        "/api/v1/ai-shopping/transcriptions",
        headers={"Content-Type": "audio/wav"},
        content=b"RIFF-fake-wav",
    )
    assert raw_resp.status_code == 200
    VoiceResponse.model_validate(raw_resp.json())


def test_missing_headers_preserve_runtime_400_and_428_contracts(
    shopping, engine, completed
) -> None:
    client, _ = shopping

    # CMB-003: edit without Idempotency-Key succeeds; confirm with headcount change returns 400 (not 422).
    created = client.post(
        "/api/v1/ai-shopping/requests",
        json={"inputType": "TEXT", "utterance": "주말 캠핑 바비큐 준비해 줘", "cookMode": "COOK"},
    )
    assert created.status_code == 201
    rid = created.json()["data"]["requestId"]

    edit_ok = client.patch(
        f"/api/v1/ai-shopping/requests/{rid}/conditions",
        json={"headcount": 4},
    )
    assert edit_ok.status_code == 200

    cmb003_missing = client.patch(
        f"/api/v1/ai-shopping/requests/{rid}/conditions",
        json={"confirm": True},
    )
    assert cmb003_missing.status_code == 400
    assert cmb003_missing.json()["error"]["code"] == "VALIDATION_ERROR"
    ErrorResponse.model_validate(cmb003_missing.json())

    # Confirm cleanly with Idempotency-Key so CMB-004 can be tested next.
    assert (
        client.patch(
            f"/api/v1/ai-shopping/requests/{rid}/conditions",
            json={"confirm": True},
            headers={"Idempotency-Key": str(uuid4())},
        ).status_code
        == 200
    )

    # CMB-004: missing Idempotency-Key returns 400 VALIDATION_ERROR (not 422).
    cmb004_missing = client.post(f"/api/v1/ai-shopping/requests/{rid}/event-cards")
    assert cmb004_missing.status_code == 400
    assert cmb004_missing.json()["error"]["code"] == "VALIDATION_ERROR"
    ErrorResponse.model_validate(cmb004_missing.json())

    # CMB-010: missing Idempotency-Key returns 400 VALIDATION_ERROR (not 422).
    cmb010_missing = client.post(
        "/api/v1/combinations",
        json={"requestId": rid, "eventCardId": str(uuid4())},
    )
    assert cmb010_missing.status_code == 400
    assert cmb010_missing.json()["error"]["code"] == "VALIDATION_ERROR"
    ErrorResponse.model_validate(cmb010_missing.json())

    # Set up a stored combination for CMB-012/014/016/017/018 missing-header checks.
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()
    cid = completed[1].combinationId
    item_id = completed[1].items[0].itemId

    app = create_app(Settings(_env_file=None, db_password="test", trust_gateway=True))

    def database():
        with Session(engine) as db:
            yield db

    app.dependency_overrides[get_db] = database

    with TestClient(app, headers={"X-User-Id": "user-1"}) as cmb_client:
        # CMB-012: missing If-Match -> 428 PRECONDITION_REQUIRED
        r012 = cmb_client.patch(f"/api/v1/combinations/{cid}", json={"title": "새 제목"})
        assert r012.status_code == 428
        assert r012.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        ErrorResponse.model_validate(r012.json())

        # CMB-014: missing If-Match -> 428 PRECONDITION_REQUIRED
        r014 = cmb_client.put(
            f"/api/v1/combinations/{cid}/items/{item_id}/product",
            json={"productId": "prod-alt-001"},
        )
        assert r014.status_code == 428
        assert r014.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        ErrorResponse.model_validate(r014.json())

        # CMB-016: missing If-Match -> 428 PRECONDITION_REQUIRED
        r016 = cmb_client.post(
            f"/api/v1/combinations/{cid}/items",
            json={"productId": "prod-side-001", "section": "SIDE", "quantity": 1},
        )
        assert r016.status_code == 428
        assert r016.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        ErrorResponse.model_validate(r016.json())

        # CMB-017: missing If-Match -> 428 PRECONDITION_REQUIRED
        r017 = cmb_client.patch(
            f"/api/v1/combinations/{cid}/items/{item_id}",
            json={"excluded": True},
        )
        assert r017.status_code == 428
        assert r017.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        ErrorResponse.model_validate(r017.json())

        # CMB-018: missing Idempotency-Key -> 400 VALIDATION_ERROR; missing If-Match -> 428 PRECONDITION_REQUIRED
        r018_no_key = cmb_client.put(
            f"/api/v1/combinations/{cid}/saved",
            headers={"If-Match": "1"},
            json={"saved": True},
        )
        assert r018_no_key.status_code == 400
        assert r018_no_key.json()["error"]["code"] == "VALIDATION_ERROR"
        ErrorResponse.model_validate(r018_no_key.json())

        r018_no_match = cmb_client.put(
            f"/api/v1/combinations/{cid}/saved",
            headers={"Idempotency-Key": str(uuid4())},
            json={"saved": True},
        )
        assert r018_no_match.status_code == 428
        assert r018_no_match.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        ErrorResponse.model_validate(r018_no_match.json())


def test_demo_3_11_3_normal_and_missing_headcount_flows_match_openapi_envelopes(
    flow,  # noqa: F811
) -> None:
    """3.11.3 시연 시나리오(정상 1건 + 인원 누락→보완 확정 1건)와 OpenAPI 응답 모델 100% 일치 검증."""
    client, _, repo = flow
    client.app.state.settings.internal_key = "internal-demo-key"
    spec = client.get("/openapi.json").json()

    cmb001_examples = spec["paths"]["/api/v1/ai-shopping/requests"]["post"]["requestBody"][
        "content"
    ]["application/json"]["examples"]
    cmb003_examples = spec["paths"]["/api/v1/ai-shopping/requests/{requestId}/conditions"][
        "patch"
    ]["requestBody"]["content"]["application/json"]["examples"]
    cmb012_examples = spec["paths"]["/api/v1/combinations/{combinationId}"]["patch"][
        "requestBody"
    ]["content"]["application/json"]["examples"]
    cmb018_examples = spec["paths"]["/api/v1/combinations/{combinationId}/saved"]["put"][
        "requestBody"
    ]["content"]["application/json"]["examples"]

    # --- 시나리오 1: 정상 입력 1건 (CMB-001 -> 002 -> 003 -> 004 -> 005 -> 010 -> 006 -> 011 -> 012 -> 018 -> CMB-I01) ---
    r_create = client.post(
        "/api/v1/ai-shopping/requests",
        json=cmb001_examples["normal_complete"]["value"],
    )
    assert r_create.status_code == 201
    created = ShoppingRequestEnvelope.model_validate(r_create.json())
    assert created.data.missingFields == []
    assert created.data.status == "EXTRACTED"
    rid = created.data.requestId

    r_get = client.get(f"/api/v1/ai-shopping/requests/{rid}")
    assert r_get.status_code == 200
    ShoppingRequestEnvelope.model_validate(r_get.json())

    # 인원 미변경 확정: Idempotency-Key 없이도 성공
    r_confirm = client.patch(
        f"/api/v1/ai-shopping/requests/{rid}/conditions",
        json=cmb003_examples["confirm_normal"]["value"],
    )
    assert r_confirm.status_code == 200
    confirmed = ShoppingRequestEnvelope.model_validate(r_confirm.json())
    assert confirmed.data.status == "CONFIRMED"

    r_cards_job = client.post(
        f"/api/v1/ai-shopping/requests/{rid}/event-cards",
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert r_cards_job.status_code == 202
    cards_job = AcceptedJobEnvelope.model_validate(r_cards_job.json())

    r_cards_status = client.get(f"/api/v1/ai-shopping/jobs/{cards_job.data.jobId}")
    assert r_cards_status.status_code == 200
    GenerationJobStatusEnvelope.model_validate(r_cards_status.json())

    r_cards = client.get(f"/api/v1/ai-shopping/requests/{rid}/event-cards")
    assert r_cards.status_code == 200
    cards_env = EventCardsEnvelope.model_validate(r_cards.json())
    assert cards_env.data.totalCount >= 1
    selected_card_id = cards_env.data.cards[0].eventCardId

    r_cmb_job = client.post(
        "/api/v1/combinations",
        headers={"Idempotency-Key": str(uuid4())},
        json={"requestId": rid, "eventCardId": selected_card_id},
    )
    assert r_cmb_job.status_code == 202
    cmb_job = AcceptedJobEnvelope.model_validate(r_cmb_job.json())

    assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))

    r_job_done = client.get(f"/api/v1/ai-shopping/jobs/{cmb_job.data.jobId}")
    assert r_job_done.status_code == 200
    job_done = GenerationJobStatusEnvelope.model_validate(r_job_done.json())
    assert job_done.data.status == "SUCCEEDED"
    assert job_done.data.resultId is not None
    cid = job_done.data.resultId

    r_detail = client.get(f"/api/v1/combinations/{cid}")
    assert r_detail.status_code == 200
    detail = DetailEnvelope.model_validate(r_detail.json())
    assert detail.data.version == 1

    r_patch = client.patch(
        f"/api/v1/combinations/{cid}",
        headers={"If-Match": str(detail.data.version)},
        json=cmb012_examples["rename_combination"]["value"],
    )
    assert r_patch.status_code == 200
    updated = UpdateEnvelope.model_validate(r_patch.json())
    assert updated.data.version == 2

    r_save = client.put(
        f"/api/v1/combinations/{cid}/saved",
        headers={
            "Idempotency-Key": str(uuid4()),
            "If-Match": str(updated.data.version),
        },
        json=cmb018_examples["save_combination"]["value"],
    )
    assert r_save.status_code == 200
    saved = CombinationSaveEnvelope.model_validate(r_save.json())
    assert saved.data.saved is True

    r_snapshot = client.get(
        f"/internal/v1/combinations/{cid}/snapshot",
        params={"userId": "user-a"},
        headers={"X-Internal-Key": "internal-demo-key"},
    )
    assert r_snapshot.status_code == 200
    CombinationSnapshotEnvelope.model_validate(r_snapshot.json())

    # --- 시나리오 2: 인원 누락 입력 -> 인원 보완/확정 1건 ---
    r_missing = client.post(
        "/api/v1/ai-shopping/requests",
        json=cmb001_examples["missing_headcount"]["value"],
    )
    assert r_missing.status_code == 201
    missing_env = ShoppingRequestEnvelope.model_validate(r_missing.json())
    assert "HEADCOUNT" in missing_env.data.missingFields
    assert missing_env.data.conditions.headcount is None
    missing_rid = missing_env.data.requestId

    # 인원 보완 + 확정 시 Idempotency-Key 누락하면 400 VALIDATION_ERROR
    r_no_key = client.patch(
        f"/api/v1/ai-shopping/requests/{missing_rid}/conditions",
        json=cmb003_examples["fill_missing_headcount_and_confirm"]["value"],
    )
    assert r_no_key.status_code == 400
    assert r_no_key.json()["error"]["code"] == "VALIDATION_ERROR"

    # Idempotency-Key 포함 시 보완 + 확정 성공
    r_filled = client.patch(
        f"/api/v1/ai-shopping/requests/{missing_rid}/conditions",
        headers={"Idempotency-Key": str(uuid4())},
        json=cmb003_examples["fill_missing_headcount_and_confirm"]["value"],
    )
    assert r_filled.status_code == 200
    filled_env = ShoppingRequestEnvelope.model_validate(r_filled.json())
    assert filled_env.data.status == "CONFIRMED"
    assert filled_env.data.missingFields == []
    assert filled_env.data.conditions.headcount == 4


def test_combination_item_endpoints_match_openapi_envelopes(
    engine, completed, monkeypatch
) -> None:
    """CMB-013~017 실제 런타임 응답이 OpenAPI 응답 Envelope 모델과 100% 일치하는지 검증."""
    app, url, _, _ = make_shop(engine, completed, monkeypatch)
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        # CMB-013 대체 상품 조회
        r013 = client.get(f"{url}/items/item-rice/alternatives?sort=POPULAR")
        assert r013.status_code == 200
        alt = AlternativesEnvelope.model_validate(r013.json())
        assert alt.data.candidates
        assert all(isinstance(c.allergyNames, list) for c in alt.data.candidates)

        # CMB-015 추가 상품 검색
        r015 = client.get(f"{url}/addable-products?keyword=milk&section=SIDE&size=5")
        assert r015.status_code == 200
        addable = AddableProductsEnvelope.model_validate(r015.json())
        assert addable.data.items
        assert addable.data.items[0].warnings == ["ALLERGY", "CANNOT_EAT"]
        assert addable.data.items[0].allergyNames == ["우유"]

        # CMB-014 상품 교체 (If-Match: 1 -> version 2)
        r014 = client.put(
            f"{url}/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "new"},
        )
        assert r014.status_code == 200
        replaced = ItemEditEnvelope.model_validate(r014.json())
        assert replaced.data.version == 2
        assert replaced.data.item.allergyNames == []

        # CMB-016 상품 추가 (If-Match: 2 -> version 3)
        r016 = client.post(
            f"{url}/items",
            headers={"If-Match": "2"},
            json={"productId": "new_side", "section": "SIDE", "quantity": 1},
        )
        assert r016.status_code == 201
        added = ItemEditEnvelope.model_validate(r016.json())
        assert added.data.version == 3
        assert added.data.item.allergyNames == []

        # CMB-017 상품 빼기 (If-Match: 3 -> version 4)
        r017 = client.patch(
            f"{url}/items/{added.data.item.itemId}",
            headers={"If-Match": "3"},
            json={"excluded": True},
        )
        assert r017.status_code == 200
        excluded = ItemEditEnvelope.model_validate(r017.json())
        assert excluded.data.version == 4
        assert excluded.data.item.allergyNames == []



def test_error_schema_allows_flattened_error_metadata():
    from app.api.common import failure
    from app.schemas.openapi import ErrorResponse

    error_schema = ErrorResponse.model_json_schema()["$defs"]["ErrorDetail"]
    assert "details" not in error_schema["properties"]
    assert error_schema["additionalProperties"] is True

    response = failure(502, "LLM_UPSTREAM_ERROR", requestId="test-request")
    error = ErrorResponse.model_validate_json(response.body).error
    assert error.requestId == "test-request"
