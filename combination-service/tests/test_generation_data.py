"""Real recipe supplier and Catalog adapter, with fictional data in the private file format."""

import asyncio
import json
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from pydantic import ValidationError

from app.core.config import Settings
from app.models.generation_job import CalculatedCombination
from app.services import generation_sources
from app.services.combination_calculator import calculate_combination
from app.services.combination_catalog import CatalogCandidateProvider, CatalogError
from app.services.combination_models import parse_calculation_input
from app.services.combination_products import CatalogProducts
from app.services.generation_data import GenerationData, Source, load_generation_data, term_in
from app.services.job_worker import run_one
from app.services.quantity_policy import POLICIES
from tests.generation_data_sample import PRODUCTS, catalog_batch, line, recipe, source
from tests.test_generation_input import CARDS, accept, cards_for, flow, snapshot_of  # noqa: F401

KEY = "test-internal-key"


def build(data=None, card="DUDU_PICK", mode="COOK", policy="ONE_SALES_UNIT", **conditions):
    supplier = GenerationData(Source.model_validate(data or source()), policy)
    conditions = {"dishes": [], "excludes": [], "allergens": [], "situation": "식사", **conditions}
    return supplier.build(SimpleNamespace(type=card), conditions, mode)


def picked(**options):
    built = build(**options)
    return built and built["recipe"]["recipeId"]


@pytest.fixture
def data_file(tmp_path):
    path = tmp_path / "generation-data.json"
    path.write_text(json.dumps(source(), ensure_ascii=False), encoding="utf-8")
    load_generation_data.cache_clear()
    yield path
    load_generation_data.cache_clear()


def ok(data):
    return httpx.Response(200, json={"success": True, "data": data, "error": None})


def asked(request):
    return json.loads(request.content)["productIds"]


def batch(change):
    """Catalog whose product rows are changed. change(row) returns a row, or None to drop it."""
    def handler(request):
        data = catalog_batch(asked(request))
        rows = [(row["productId"], change(row)) for row in data["items"]]
        return ok({
            "items": [row for _, row in rows if row],
            "notFoundIds": data["notFoundIds"] + [key for key, row in rows if not row],
        })
    return handler


def catalog(handler=None):
    """Catalog stand-in with products only: SEARCH_INGREDIENT_DATA_READY is off, as on AWS."""
    calls = []

    def default(request):
        if request.headers.get("X-Internal-Key") != KEY:
            return httpx.Response(401, json={"success": False, "data": None, "error": {}})
        if request.url.path != "/internal/v1/products/batch":
            return httpx.Response(503, json={"error": {"code": "INGREDIENT_DATA_NOT_READY"}})
        return ok(catalog_batch(asked(request)))

    def record(request):
        calls.append(request)
        return (handler or default)(request)

    client = httpx.AsyncClient(
        base_url="http://catalog-service:8082", transport=httpx.MockTransport(record)
    )
    return client, calls


def test_requested_dish_and_situation_choose_the_recipe():
    assert picked(dishes=["김치찌개"]) == "R-STEW"
    assert picked(dishes=["김치찌개"], card="SEASON") == "R-TOFU-STEW"
    assert picked(dishes=["김치 찌개"]) == "R-STEW"
    assert picked(dishes=["없는요리"]) is None
    # The situation list includes a jam, which is never suggested on its own.
    assert picked(situation="비 오는 날") == "R-SALMON"
    assert picked(situation="집들이") == "R-PASTA"  # on the menu of situations.py
    assert picked(situation="처음 듣는 상황") == "R-STEW"
    four = [picked(card=card) for card in CARDS]
    assert four == ["R-STEW", "R-SALMON", "R-PASTA", "R-TOFU-STEW"]
    assert picked(dishes=["양파잼"]) == "R-JAM"
    assert picked(dishes=["김치찌개"], mode="PREPARED") is None


def test_two_dishes_are_scaled_to_the_same_servings():
    built = build(dishes=["김치찌개", "파스타"])
    assert (built["recipe"]["recipeId"], built["recipe"]["baseServings"]) == ("R-STEW+R-PASTA", 6)
    amounts = {row["lineId"]: row["quantity"] for row in built["recipe"]["ingredients"]}
    assert (amounts["R-STEW:L1"], amounts["R-PASTA:L1"], amounts["R-STEW:L3"]) == ("600", "480", None)
    assert set(built["lineRoles"]) == set(amounts)
    assert build(dishes=["김치찌개", "없는요리"]) is None
    spec = built["packageSpecs"]["0000601"]
    assert {spec["semanticId"], *spec["otherSemanticIds"]} == {"SEM-REDPEPPER", "SEM-YELLOWPEPPER"}
    # Unknown sizes and seasonings bought as one container need no package size.
    assert not {"0000102", "0000401", "0000502"} & set(built["packageSpecs"])


@pytest.mark.parametrize(
    ("conditions", "expected"),
    [
        ({"excludes": ["돼지고기"]}, "R-TOFU-STEW"),
        ({"excludes": ["국산돼지고기"]}, "R-TOFU-STEW"),
        ({"excludes": ["고기"]}, "R-TOFU-STEW"),
        ({"excludes": ["파"]}, "R-STEW"),  # scallion, not onion
        ({"excludes": ["양파"]}, "R-TOFU-STEW"),
        ({"allergens": ["대두"]}, None),
        ({"allergens": ["새우"]}, None),  # kimchi
        ({"excludes": ["찌개"]}, None),
        ({"excludes": ["물"]}, None),
        ({"allergens": ["우유"]}, "R-STEW"),  # another soy sauce is left
    ],
)
def test_exclusions_and_allergens_never_drop_an_ingredient(conditions, expected):
    built = build(dishes=["김치찌개"], **conditions)
    assert (built and built["recipe"]["recipeId"]) == expected
    if built:
        recipe = next(r for r in source()["recipes"] if r["recipeId"] == expected)
        assert len(built["recipe"]["ingredients"]) == len(recipe["lines"])


def test_conditions_for_product_selection_are_frozen():
    avoid = build(dishes=["연어구이"], allergens=["우유"], excludes=["오이", "게"])["avoid"]
    assert avoid["terms"] == ["게", "오이", "우유"]
    assert {"MILK", "CRAB"} <= set(avoid["nameCodes"]) and "CRAB" not in avoid["allergenCodes"]
    assert {"MILK", "GOAT_MILK"} <= set(avoid["allergenCodes"])


@pytest.mark.parametrize("term", ["갑각류", "새우", "게"])
def test_product_labeled_only_as_crustacean_blocks_the_recipe(term):
    data = source()
    data["products"]["0000301"]["allergenCodes"] = ["CRUSTACEAN"]
    data["recipes"] = [recipe("R-TOFU", "두부구이", line(1, "두부", "TOFU", "300", "g"))]
    data["situations"] = []
    assert picked(data=data, dishes=["두부구이"]) == "R-TOFU"
    assert picked(data=data, dishes=["두부구이"], allergens=[term]) is None


def mixed_units(piece_product):
    """One recipe that needs kimchi by weight and by the piece."""
    data = source()
    if piece_product:
        data["ingredients"]["SEM-KIMCHI"]["productIds"].append("0000202")
        data["products"]["0000202"] = {
            "name": "시험 알배기 1포기", "quantity": "1", "unit": "ea", "allergenCodes": [],
        }
    data["recipes"] = [recipe(
        "R-MIXED", "김치말이", line(1, "김치", "KIMCHI", "300", "g", "CORE"),
        line(2, "김치", "KIMCHI", "1", "ea", "CORE"),
    )]
    data["situations"] = []
    return data


@pytest.mark.parametrize("policy", POLICIES)
def test_mixed_units_are_offered_when_every_unit_can_be_bought(policy):
    assert picked(data=mixed_units(True), dishes=["김치말이"], policy=policy) == "R-MIXED"
    # Without a product sold by the piece only the default may buy one unit instead.
    without = picked(data=mixed_units(False), dishes=["김치말이"], policy=policy)
    assert without == ("R-MIXED" if policy == "ONE_SALES_UNIT" else None)


@pytest.mark.parametrize("policy", POLICIES)
def test_mixed_units_are_checked_again_without_the_excluded_products(policy):
    left = picked(data=mixed_units(True), dishes=["김치말이"], policy=policy, excludes=["알배기"])
    assert left == ("R-MIXED" if policy == "ONE_SALES_UNIT" else None)


def test_dishes_the_policy_cannot_compute_together_are_refused_before_the_job():
    data = source()
    data["recipes"] = [
        recipe("R-A", "김치찜", line(1, "김치", "KIMCHI", "300", "g", "CORE")),
        recipe("R-B", "두부구이", line(1, "두부", "TOFU", "300", "g", "CORE"), line(2, "김치", "KIMCHI")),
    ]
    data["situations"] = []
    dishes = ["김치찜", "두부구이"]
    for dish in dishes:
        assert picked(data=data, dishes=[dish], policy="CORE_CALCULATED")
    # The kimchi amount must be known for one dish and is unknown in the other.
    assert picked(data=data, dishes=dishes, policy="CORE_CALCULATED") is None
    assert picked(data=data, dishes=dishes) == "R-A+R-B"


def test_two_dishes_keep_the_known_amount_of_a_shared_ingredient(flow, data_file, monkeypatch):  # noqa: F811
    _, _, _, candidates, _, _ = real_flow(flow, data_file, monkeypatch)
    supplier = load_generation_data(str(data_file))
    built = supplier.build(SimpleNamespace(type="DUDU_PICK"), {
        "dishes": ["돼지고기김치찌개", "두부김치찌개"], "excludes": [], "allergens": [], "situation": "",
    }, "COOK")
    request = parse_calculation_input({
        "requestId": "r", "eventCardId": "c", "headcount": 4, "pantrySemanticIds": [],
        **{key: built[key] for key in (
            "catalogVersion", "recipe", "packageSpecs", "quantityPolicy", "avoid",
        )},
    })
    result = asyncio.run(calculate_combination(request, candidates))
    kimchi = next(row for row in result["items"] if row["semanticId"] == "SEM-KIMCHI")
    # 600 g is known from one stew; the other stew has no amount.
    assert (kimchi["quantity"], kimchi["requiredQuantity"]) == (2, "600")
    assert (kimchi["quantityBasis"], kimchi["doseVerified"]) == ("KNOWN_AMOUNT_ONLY", False)


def test_recipe_with_an_amount_but_no_package_size_is_not_offered():
    data = source()
    data["recipes"][0]["lines"][2].update(quantity="100", unit="g")  # onion: no size is known
    for policy in ("ONE_SALES_UNIT", "CORE_CALCULATED"):
        names = {r.recipeId for r in GenerationData(Source.model_validate(data), policy).recipes}
        assert "R-STEW" not in names
    # The only pork product with a size is ruled out by the condition; the other has none.
    data = source()
    data["products"]["0000101"]["name"] = "시험 허브 돼지고기 300g"
    assert picked(data=data, dishes=["돼지고기김치찌개"]) == "R-STEW"
    assert picked(data=data, dishes=["돼지고기김치찌개"], excludes=["허브"]) is None


def test_name_rules():
    assert term_in("버섯", {"양송이버섯"}) and term_in("무", {"무"}) and term_in("파", {"대파"})
    assert not term_in("파", {"양파"}) and not term_in("아이스크림", {"크림"})
    data = source()
    data["ingredients"]["SEM-ONION"]["name"] = "돼지호박"
    codes = GenerationData(Source.model_validate(data)).codes
    assert codes["SEM-ONION"] == set() and {"SOY", "WHEAT"} <= codes["SEM-SOYSAUCE"]


def test_allergen_on_half_of_the_labels_blocks_the_ingredient():
    data = source()
    assert "MILK" not in GenerationData(Source.model_validate(data)).codes["SEM-SOYSAUCE"]
    data["ingredients"]["SEM-SOYSAUCE"]["productIds"].remove("0000503")
    assert "MILK" in GenerationData(Source.model_validate(data)).codes["SEM-SOYSAUCE"]
    assert picked(data=data, dishes=["돼지고기김치찌개"], allergens=["우유"]) is None


def test_experiment_policies_only_offer_recipes_they_can_calculate():
    def usable(policy):
        return {r.recipeId for r in GenerationData(Source.model_validate(source()), policy).recipes}

    assert len(usable("ONE_SALES_UNIT")) == 5
    assert usable("CALCULATED_ONLY") == {"R-PASTA", "R-SALMON"}
    assert usable("SUPPORT_LIST") == {"R-PASTA", "R-SALMON", "R-JAM"}
    assert usable("CORE_CALCULATED") == {"R-STEW", "R-PASTA", "R-SALMON", "R-JAM"}
    assert build(dishes=["연어구이"], policy="CALCULATED_ONLY")["quantityPolicy"] == "CALCULATED_ONLY"


@pytest.mark.parametrize(
    "change",
    [
        lambda d: d.update(formatVersion="other"),
        lambda d: d.update(recipes=[]),
        lambda d: d["recipes"].append(d["recipes"][0]),
        lambda d: d["recipes"][0]["lines"][0].update(semanticId="SEM-NONE"),
        lambda d: d["recipes"][0]["lines"][0].update(quantity="0"),
        lambda d: d["recipes"][0]["lines"][0].update(unit=None),
        lambda d: d["products"].pop("0000101"),
        lambda d: d["products"]["0000101"].update(quantity="0"),
        lambda d: d["products"]["0000101"].update(quantity=None),
        lambda d: d["products"]["0000101"].update(unit=None),
        lambda d: d["ingredients"]["SEM-PORK"].update(productIds=["0000101"] * 201),
        lambda d: d["ingredients"]["SEM-PORK"].update(productIds=[]),
        lambda d: d["situations"][0]["recipeIds"].append("R-NONE"),
    ],
)
def test_broken_data_is_refused_without_printing_it(tmp_path, change):
    data = source()
    change(data)
    path = tmp_path / "broken.json"
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    with pytest.raises(ValueError) as error:
        load_generation_data(str(path))
    assert "돼지고기" not in str(error.value) and error.value.__suppress_context__


def ask(handler=None, key=KEY, semantic_id="SEM-PORK", ingredients=None):
    client, calls = catalog(handler)
    ingredients = ingredients or Source.model_validate(source()).ingredients

    async def run():
        async with client:
            return await CatalogCandidateProvider(client, key, ingredients).candidates(semantic_id, "이름")

    try:
        return asyncio.run(run()), calls
    except CatalogError as error:
        return error.code, calls


def test_candidates_are_read_by_the_product_ids_in_the_file():
    rows, [request] = ask()
    assert (request.method, request.url.path) == ("POST", "/internal/v1/products/batch")
    assert asked(request) == ["0000101", "0000102"]
    assert [row.product_id for row in rows] == ["0000101", "0000102"]
    assert rows[0].allergen_codes == {"PORK"} and rows[0].selling_price_krw == 5000
    assert (rows[0].semantic_ids, rows[0].ingredient_names) == ({"SEM-PORK"}, ("돼지고기",))


def test_a_shared_product_keeps_every_link_and_the_names_catalog_adds():
    label = [{"semanticId": "SEM-PORK", "name": "돼지고기"}]
    [row], _ = ask(batch(lambda row: {**row, "ingredients": label}), semantic_id="SEM-REDPEPPER")
    # Bought only for what the file says. A name Catalog knows can still rule the product out.
    assert row.semantic_ids == {"SEM-REDPEPPER", "SEM-YELLOWPEPPER"}
    assert row.ingredient_names == ("빨강파프리카", "노랑파프리카", "돼지고기")


def test_a_product_catalog_no_longer_has_is_not_a_candidate():
    rows, _ = ask(batch(lambda row: None if row["productId"] == "0000101" else row))
    assert [row.product_id for row in rows] == ["0000102"]


def test_an_ingredient_missing_from_the_worker_file_does_not_call_catalog():
    assert ask(semantic_id="SEM-OTHER") == ("CATALOG_DATA_NOT_READY", [])


def failing(status, body=None):
    return lambda request: httpx.Response(status, json=body)


def unreachable(request):
    raise httpx.ConnectError("refused", request=request)


@pytest.mark.parametrize(
    ("handler", "code", "attempts"),
    [
        (failing(503), "CATALOG_UNAVAILABLE", 2),
        (failing(500), "CATALOG_UNAVAILABLE", 2),
        (failing(400), "CATALOG_UNAVAILABLE", 1),
        (lambda request: httpx.Response(200, text="<html>"), "CATALOG_RESPONSE_INVALID", 1),
        # Every ID must come back once, as a product or as not found.
        (lambda request: ok({"items": []}), "CATALOG_RESPONSE_INVALID", 1),
        (lambda request: ok({"items": [], "notFoundIds": ["0000101"]}), "CATALOG_RESPONSE_INVALID", 1),
        (lambda request: ok(catalog_batch(["0000101", "0000102", "0000201"])), "CATALOG_RESPONSE_INVALID", 1),
        (unreachable, "CATALOG_UNAVAILABLE", 2),
    ],
)
def test_catalog_failures_become_fixed_codes(handler, code, attempts):
    result, calls = ask(handler)
    assert (result, len(calls)) == (code, attempts)


def test_wrong_internal_key_is_a_failure_not_an_empty_result():
    assert ask(key="wrong")[0] == "CATALOG_UNAVAILABLE"


def real_flow(flow, data_file, monkeypatch, handler=None):  # noqa: F811
    """Turn samples off and use the data file. Returns the client, the repository and Catalog."""
    client, sessions, repo = flow
    settings = client.app.state.settings
    settings.generation_sample_data = False
    settings.generation_data_path, settings.internal_key = str(data_file), KEY
    http, calls = catalog(handler)
    monkeypatch.setattr(generation_sources.httpx, "AsyncClient", lambda **_: http)
    return client, sessions, repo, generation_sources.create_candidates(settings), http, calls


def status_of(client, accepted):
    path = "/api/v1/ai-shopping/jobs/" + accepted.json()["data"]["jobId"]
    return client.get(path).json()["data"]


def test_card_to_detail_uses_catalog_products_when_samples_are_off(flow, data_file, monkeypatch):  # noqa: F811
    from app.api.combination_details import current_products

    client, sessions, repo, candidates, http, calls = real_flow(flow, data_file, monkeypatch)
    client.app.dependency_overrides[current_products] = lambda: CatalogProducts(http, KEY)
    path, cards = cards_for(client, "집들이 4명 김치찌개", allergens=["우유"])
    accepted = accept(client, path, cards["DUDU_PICK"])
    assert accepted.status_code == 202, accepted.text
    calculation = snapshot_of(sessions, accepted)["calculationInput"]
    assert calculation["recipe"]["recipeId"] == "R-STEW"
    assert calculation["quantityPolicy"] == "ONE_SALES_UNIT"
    assert asyncio.run(run_one(repo, candidates))
    status = status_of(client, accepted)
    assert status["status"] == "SUCCEEDED", status
    assert {request.url.path for request in calls} == {"/internal/v1/products/batch"}
    detail = client.get("/api/v1/combinations/" + status["resultId"])
    assert detail.status_code == 200, detail.text
    items = {row["productId"]: row for row in detail.json()["data"]["mainItems"]}
    # Four servings: 400 g pork, 600 g kimchi, one onion product, one milk-free soy sauce.
    assert {key: row["quantity"] for key, row in items.items()} == {
        "0000101": 2, "0000201": 2, "0000401": 1, "0000502": 1,
    }
    assert detail.json()["data"]["totalAmount"] == 10000 + 12000 + 2000 + 4000
    assert {key: PRODUCTS[key][4] for key in items} == {
        key: row["discountPrice"] for key, row in items.items()
    }


@pytest.mark.parametrize(
    ("handler", "code"),
    [
        (failing(503), "CATALOG_UNAVAILABLE"),
        (batch(lambda row: None), "COMBINATION_INCOMPLETE"),
        (batch(lambda row: {**row, "saleStatus": "SOLD_OUT", "soldOut": True}), "COMBINATION_INCOMPLETE"),
        (batch(lambda row: {**row, "catalogVersion": "other"}), "CATALOG_VERSION_MISMATCH"),
    ],
)
def test_missing_catalog_data_fails_the_job(flow, data_file, monkeypatch, handler, code):  # noqa: F811
    client, _, repo, candidates, _, _ = real_flow(flow, data_file, monkeypatch, handler)
    path, cards = cards_for(client, "집들이 4명")
    accepted = accept(client, path, cards["DEFAULT"])
    assert asyncio.run(run_one(repo, candidates))
    status = status_of(client, accepted)
    assert (status["status"], status["errorCode"], status["resultId"]) == ("FAILED", code, None)


@pytest.mark.parametrize(("text", "conditions", "count"), [
    ("집들이 4명", {}, 4),
    ("집들이 4명", {"allergens": ["새우"]}, 2),  # no kimchi
    ("집들이 4명 김치찌개", {"excludes": ["돼지고기"]}, 1),
    ("집들이 4명 김치찌개", {"allergens": ["새우"]}, 0),
    ("홈베이킹 4명", {"allergens": ["우유", "계란", "복숭아"]}, 0),
    ("빵 구울 거야 2명", {}, 0),  # nothing to bake in this data
])
def test_every_card_shown_leads_to_a_combination(
    flow, data_file, monkeypatch, text, conditions, count  # noqa: F811
):
    client, _, repo, candidates, _, _ = real_flow(flow, data_file, monkeypatch)
    path, cards = cards_for(client, text, **conditions)
    # No card is a finished answer, not "still working" (404) and not a failure to retry.
    response = client.get(path + "/event-cards")
    assert (response.status_code, len(response.json()["data"]["cards"])) == (200, count)
    for card in cards.values():
        accepted = accept(client, path, card)
        assert accepted.status_code == 202, accepted.text
        assert asyncio.run(run_one(repo, candidates))
        assert status_of(client, accepted)["status"] == "SUCCEEDED"


def test_worker_does_not_buy_an_unlabeled_product_that_names_a_shellfish(
    flow, data_file, monkeypatch  # noqa: F811
):
    def renamed(row):
        return {**row, "name": "시험 새우간장", "allergens": []} if row["productId"] == "0000501" else row

    data = source()
    data["products"]["0000501"].update(name="시험 새우간장", allergenCodes=[])
    data_file.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    client, sessions, repo, candidates, _, _ = real_flow(flow, data_file, monkeypatch, batch(renamed))
    for allergens, expected in (([], "0000501"), (["갑각류"], "0000502")):
        path, _ = cards_for(client, "집들이 2명", allergens=allergens)
        cards = client.get(path + "/event-cards").json()["data"]["cards"]
        salmon = next(card for card in cards if card["title"].endswith("연어구이"))
        accepted = accept(client, path, salmon["eventCardId"])
        assert asyncio.run(run_one(repo, candidates))
        result = status_of(client, accepted)
        assert result["status"] == "SUCCEEDED", result
        with sessions() as db:
            bought = db.get(CalculatedCombination, result["resultId"]).calculation["items"]
        assert expected in {row["productId"] for row in bought}


def test_sold_out_products_are_skipped(flow, data_file, monkeypatch):  # noqa: F811
    def cheapest_sold_out(row):
        return {**row, "saleStatus": "SOLD_OUT", "soldOut": True} if row["productId"] == "0000501" else row

    client, sessions, repo, candidates, _, _ = real_flow(
        flow, data_file, monkeypatch, batch(cheapest_sold_out)
    )
    path, cards = cards_for(client, "집들이 4명 김치찌개")
    accepted = accept(client, path, cards["DUDU_PICK"])
    assert asyncio.run(run_one(repo, candidates))
    result = status_of(client, accepted)
    assert result["status"] == "SUCCEEDED", result
    with sessions() as db:
        bought = db.get(CalculatedCombination, result["resultId"]).calculation["items"]
    assert "0000502" in {row["productId"] for row in bought}


def test_missing_data_file_is_503(flow, data_file, monkeypatch):  # noqa: F811
    client, *_ = real_flow(flow, data_file, monkeypatch)
    path, cards = cards_for(client, "집들이 4명 김치찌개")

    def code():
        response = accept(client, path, cards["DUDU_PICK"])
        return response.status_code, response.json()["error"]["code"]

    client.app.state.settings.generation_data_path = str(data_file.parent / "missing.json")
    assert code() == (503, "GENERATION_INPUT_NOT_READY")
    client.app.state.settings.generation_data_path = ""
    assert code() == (503, "GENERATION_INPUT_NOT_READY")


def settings(**values):
    return Settings(_env_file=None, db_password="test", **values)


def test_sources_and_settings():
    with pytest.raises(RuntimeError):
        generation_sources.create_candidates(settings())
    with pytest.raises(RuntimeError, match="cannot be read"):
        generation_sources.create_candidates(settings(generation_data_path="missing.json"))
    assert generation_sources.recipe_inputs(settings()) is None
    assert settings().generation_quantity_policy == "ONE_SALES_UNIT"
    with pytest.raises(ValidationError):
        settings(generation_quantity_policy="ANYTHING")


def test_policy_comparison_prints_counts_only(data_file):
    script = Path(__file__).parents[1] / "scripts/compare_quantity_policies.py"
    process = subprocess.run(
        [sys.executable, "-B", str(script), "--data", str(data_file)],
        capture_output=True, text=True, encoding="utf-8", check=False,
    )
    assert process.returncode == 0, process.stderr
    report = json.loads(process.stdout)
    counts = {name: row["usableRecipes"] for name, row in report["policies"].items()}
    assert counts == {
        "ONE_SALES_UNIT": 5, "CALCULATED_ONLY": 2, "SUPPORT_LIST": 3, "CORE_CALCULATED": 4,
    }
    assert "찌개" not in process.stdout
