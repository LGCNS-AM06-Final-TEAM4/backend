"""Card selection -> CMB-010 -> worker -> CMB-006 -> CMB-011 with the bundled sample data."""

import asyncio
import json
from types import SimpleNamespace
from uuid import uuid4

import pytest
from sqlalchemy import func, select

from app.core.config import Settings
from app.models.generation_job import GenerationJob
from app.models.shopping import Shopping
from app.schemas.combination_detail import CurrentProduct
from app.services.combination_editor import CombinationError
from app.services.generation_samples import SampleProducts, create_candidates, sample_data
from app.services.job_repository import JobRepository
from app.services.job_worker import run_one
from tests.test_confirmation import create
from tests.test_generation_jobs import counts

CARDS = ("DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT")


def sample_settings(enabled=True):
    return Settings(_env_file=None, db_password="test", generation_sample_data=enabled)


def key():
    return {"Idempotency-Key": str(uuid4())}


@pytest.fixture
def flow(shopping):
    client, sessions = shopping
    client.app.state.settings.generation_sample_data = True
    repo = client.app.state.generation_repository = JobRepository(sessions)
    return client, sessions, repo


def cards_for(client, utterance, **conditions):
    path = create(client, utterance)
    response = client.patch(
        path + "/conditions", json={"confirm": True, **conditions}, headers=key()
    )
    assert response.status_code == 200, response.text
    assert client.post(path + "/event-cards", headers=key()).status_code == 202
    cards = client.get(path + "/event-cards").json()["data"]["cards"]
    return path, {card["type"]: card["eventCardId"] for card in cards}


def accept(client, path, card_id, headers=None):
    return client.post(
        "/api/v1/combinations",
        json={"requestId": path.rsplit("/", 1)[1], "eventCardId": card_id},
        headers=headers or key(),
    )


def job_count(sessions):
    with sessions() as db:
        return db.scalar(select(func.count()).select_from(GenerationJob))


def snapshot_of(sessions, response):
    with sessions() as db:
        return db.get(GenerationJob, response.json()["data"]["jobId"]).snapshot


@pytest.mark.parametrize("card_type", CARDS)
def test_selected_card_becomes_a_readable_combination(flow, card_type):
    client, _, repo = flow
    path, cards = cards_for(client, "집들이 4명")
    accepted = accept(client, path, cards[card_type])
    assert accepted.status_code == 202, accepted.text
    assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    status = client.get(
        "/api/v1/ai-shopping/jobs/" + accepted.json()["data"]["jobId"]
    ).json()["data"]
    assert status["status"] == "SUCCEEDED", status
    detail = client.get("/api/v1/combinations/" + status["resultId"])
    assert detail.status_code == 200, detail.text
    data = detail.json()["data"]
    assert data["mainItems"] and data["soldOutCount"] == 0
    assert data["totalAmount"] == sum(item["amount"] for item in data["mainItems"]) > 0
    assert all(item["name"].startswith("[샘플] ") for item in data["mainItems"])


def test_confirmed_conditions_are_frozen_into_the_job(flow):
    client, sessions, _ = flow
    path, cards = cards_for(client, "집들이 4명 김치찌개", excludes=["돼지고기"])
    snapshot = snapshot_of(sessions, accept(client, path, cards["DEFAULT"]))
    calculation = snapshot["calculationInput"]
    assert calculation["headcount"] == 4
    assert calculation["recipe"]["recipeId"] == "SAMPLE:KIMCHI-STEW"
    names = {row["name"] for row in calculation["recipe"]["ingredients"]}
    assert "김치" in names and "돼지고기" not in names
    assert calculation["pantrySemanticIds"] == []
    assert snapshot["conditionRevision"] == 2
    assert snapshot["eventContext"]["situationKey"] == "집들이"
    assert snapshot["eventContext"]["mode"] == "COOK"


def test_cards_that_cannot_be_used_do_not_create_jobs(flow):
    client, sessions, _ = flow
    path, cards = cards_for(client, "집들이 4명")
    card = cards["DEFAULT"]

    def code(response):
        return response.status_code, response.json()["error"]["code"]

    not_found = (404, "EVENT_CARD_NOT_FOUND")
    assert code(accept(client, path, "other-card")) == not_found
    assert code(accept(client, "/not-a-uuid", card)) == not_found
    assert code(accept(client, "/" + str(uuid4()), card)) == not_found
    assert code(accept(client, path, card, {**key(), "X-User-Id": "user-b"})) == not_found
    changed = client.patch(path + "/conditions", json={"headcount": 2})
    assert changed.status_code == 200
    assert code(accept(client, path, card)) == (409, "CONDITIONS_NOT_CONFIRMED")
    # Confirming again makes a new revision, so the old card no longer belongs to it.
    client.patch(path + "/conditions", json={"confirm": True}, headers=key())
    assert code(accept(client, path, card)) == not_found
    with sessions.begin() as db:
        db.get(Shopping, path.rsplit("/", 1)[1]).expires = 0
    assert code(accept(client, path, card)) == not_found
    assert job_count(sessions) == 0


def cancel(client, job_id, user="user-a"):
    response = client.delete("/api/v1/ai-shopping/jobs/" + job_id, headers={"X-User-Id": user})
    return response.status_code, response.json()["error"]["code"] if response.content else None


@pytest.mark.parametrize("claimed", [False, True])
def test_canceled_combination_job_leaves_no_result(flow, claimed):
    client, _, repo = flow
    path, cards = cards_for(client, "집들이 4명")
    headers = key()
    job_id = accept(client, path, cards["DEFAULT"], headers).json()["data"]["jobId"]
    claim = repo.claim() if claimed else None
    not_found = (404, "JOB_NOT_FOUND")
    assert cancel(client, job_id, "user-b") == cancel(client, str(uuid4())) == not_found
    assert cancel(client, job_id) == (204, None)
    assert cancel(client, job_id) == (409, "JOB_ALREADY_FINISHED")
    status = client.get("/api/v1/ai-shopping/jobs/" + job_id).json()["data"]
    assert (status["type"], status["status"]) == ("COMBINATION", "CANCELED")
    assert status["resultId"] is None and status["errorCode"] is None
    if claimed:
        assert not repo.renew(claim)
        assert not repo.fail(claim, "COMBINATION_EXECUTION_FAILED")
    assert not asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    assert counts(repo) == (1, 0, 0)
    # The same key replays the canceled job; the card is still usable with a new key.
    replay = accept(client, path, cards["DEFAULT"], headers).json()["data"]
    assert replay == {"jobId": job_id, "status": "CANCELED"}
    again = accept(client, path, cards["DEFAULT"]).json()["data"]
    assert again["jobId"] != job_id and again["status"] == "RUNNING"
    assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    assert counts(repo) == (2, 1, 1)


def test_cancel_while_worker_calculates_discards_the_result(flow):
    client, _, repo = flow
    path, cards = cards_for(client, "집들이 4명")
    job_id = accept(client, path, cards["DEFAULT"]).json()["data"]["jobId"]
    complete, attempts = repo.complete, []

    def cancel_first(*args):
        attempts.append(cancel(client, job_id))
        attempts.append(complete(*args))
        return attempts[-1]

    repo.complete = cancel_first
    assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    assert attempts == [(204, None), False]
    assert counts(repo) == (1, 0, 0)


@pytest.mark.parametrize("outcome", ["SUCCEEDED", "FAILED"])
def test_finished_combination_job_cannot_be_canceled(flow, outcome):
    client, _, repo = flow
    path, cards = cards_for(client, "집들이 4명")
    job_id = accept(client, path, cards["DEFAULT"]).json()["data"]["jobId"]
    if outcome == "SUCCEEDED":
        assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    else:
        assert repo.fail(repo.claim(), "COMBINATION_INCOMPLETE")
    assert cancel(client, job_id) == (409, "JOB_ALREADY_FINISHED")
    assert client.get("/api/v1/ai-shopping/jobs/" + job_id).json()["data"]["status"] == outcome


def test_replay_survives_later_condition_changes(flow):
    client, sessions, repo = flow
    path, cards = cards_for(client, "집들이 4명")
    headers = key()
    first = accept(client, path, cards["DEFAULT"], headers).json()
    client.patch(path + "/conditions", json={"headcount": 2})
    assert accept(client, path, cards["DEFAULT"], headers).json() == first
    # A racing replay passes the first lookup, then finds the card gone inside the transaction.
    lookup, calls = repo.existing, []

    def missed_once(*args):
        calls.append(args)
        return None if len(calls) == 1 else lookup(*args)

    repo.existing = missed_once
    assert accept(client, path, cards["DEFAULT"], headers).json() == first
    assert len(calls) == 2 and job_count(sessions) == 1


def test_disabled_by_default_and_unknown_dish_is_not_replaced(flow):
    client, sessions, _ = flow
    assert Settings(_env_file=None, db_password="test").generation_sample_data is False
    path, cards = cards_for(client, "집들이 4명", dishes=["마라탕"])
    response = accept(client, path, cards["DEFAULT"])
    assert (response.status_code, response.json()["error"]["code"]) == (
        503, "GENERATION_INPUT_NOT_READY",
    )
    path, cards = cards_for(client, "집들이 4명")
    client.app.state.settings.generation_sample_data = False
    assert accept(client, path, cards["DEFAULT"]).status_code == 503
    assert job_count(sessions) == 0


def build(card_type="DEFAULT", mode="COOK", **conditions):
    values = {"dishes": [], "excludes": [], "allergens": [], **conditions}
    return sample_data().build(SimpleNamespace(type=card_type), values, mode)


def names(built):
    return [row["name"] for row in built["recipe"]["ingredients"]]


def test_sample_exclusions():
    # "파" is neither onion nor pasta; "양송이버섯" is a mushroom.
    assert names(build(dishes=["파스타"], excludes=["파"])) == names(build(dishes=["파스타"]))
    assert "버섯" not in names(build(dishes=["불고기"], excludes=["양송이 버섯"]))
    assert "베이컨" not in names(build(dishes=["파스타"], allergens=["돼지고기"]))
    assert build(dishes=["치킨"], excludes=["닭고기"]) is None
    assert build(dishes=["떡볶이"], excludes=["매운 음식"]) is None
    # Without a requested dish, another compatible recipe is used.
    assert build(allergens=["새우"])["recipe"]["recipeId"] != "SAMPLE:KIMCHI-STEW"


def test_sample_modes_and_multiple_dishes():
    both = build(dishes=["김치찌개", "볶음밥"])
    assert both["recipe"]["recipeId"] == "SAMPLE:KIMCHI-STEW+FRIED-RICE"
    assert names(both).count("양파") == 2 and len(both["lineRoles"]) == len(names(both))
    assert build(dishes=["김치찌개", "마라탕"]) is None
    assert names(build(dishes=["카레"], mode="PREPARED")) == ["카레 간편식"]
    assert build(dishes=["카레"], mode="PREPARED", allergens=["밀"]) is None


def test_every_sample_recipe_can_be_calculated():
    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    source = sample_data()
    for dish in source.recipes:
        for mode in ("COOK", "PREPARED"):
            built = build(dishes=[dish], mode=mode)
            data = json.loads(json.dumps({
                "requestId": "r", "eventCardId": "c", "headcount": 20, "pantrySemanticIds": [],
                **{name: built[name] for name in ("catalogVersion", "recipe", "packageSpecs")},
            }))
            result = asyncio.run(
                calculate_combination(parse_calculation_input(data), create_candidates(sample_settings()))
            )
            assert result["status"] == "SUCCEEDED" and result["totalAmount"] > 0, (dish, mode)


def test_non_sample_products_still_come_from_catalog():
    from app.schemas.combination_detail import DetailContext, ItemAssignment

    def item(product_id):
        return ItemAssignment(
            itemId=product_id, productId=product_id, skuId=None, role="MAIN", excluded=False
        )

    class Catalog:
        async def current(self, context, owner, reviews):
            return [
                CurrentProduct(
                    productId=row.productId, skuId=None, name="실제 상품", imageUrl=None,
                    price=100, discountPrice=100, saleStatus="ON_SALE", soldOut=False,
                    warnings=[], allergyChecked=False,
                )
                for row in context.items
            ]

    context = DetailContext(
        combinationId="c", title="t", imageUrl=None, saved=False, version=1,
        draftSavedAt="2026-12-24T00:00:00Z", sliderLevel=0, sliderLevels=[], pantryLabels={},
        items=[item("0001"), item("SAMPLE-TOFU")],
    )
    reviews = [
        {"productId": "0001", "skuId": None, "warnings": [], "allergyChecked": False},
        {
            "productId": "SAMPLE-TOFU", "skuId": None,
            "warnings": ["ALLERGY"], "allergyChecked": True,
        },
    ]
    products = SampleProducts(Catalog())
    rows = asyncio.run(products.current(context, "user", reviews))
    assert [row.name for row in rows] == ["실제 상품", "[샘플] 두부"]
    # Stored warnings survive the sample lookup, as they do for Catalog products.
    assert rows[1].warnings == ["ALLERGY"] and rows[1].allergyChecked is True
    with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
        asyncio.run(products.current(context, "user", reviews[:1]))


def test_sample_worker_does_not_start_when_sample_data_is_off():
    with pytest.raises(RuntimeError, match="GENERATION_SAMPLE_DATA"):
        create_candidates(sample_settings(enabled=False))


@pytest.mark.parametrize("field", ["excludes", "allergens"])
@pytest.mark.parametrize(
    "dish,term,blocked",
    [
        ("파스타", "토마토", "토마토소스"),
        ("피자", "토마토", "토마토소스"),
        ("크림파스타", "크림", "생크림"),
        ("떡볶이", "떡", None),
        ("떡볶이", "쌀", None),
        ("카레", "카레", None),
        ("샌드위치", "빵", None),
        ("파스타", "면", None),
        ("라면", "면", None),
    ],
)
def test_sample_terms_cover_processed_ingredients(field, dish, term, blocked):
    result = build(dishes=[dish], **{field: [term]})
    # None: the ingredient that defines the dish is excluded, so the dish is not offered.
    assert result is None if blocked is None else blocked not in names(result)


MEATS = {
    "소고기": {"BEEF"},
    "돼지고기": {"PORK", "PORK-BELLY", "BACON", "HAM"},
    "닭고기": {"CHICKEN"},
}
ALL_MEATS = set().union(*MEATS.values())


@pytest.mark.parametrize(
    "term,expected",
    [
        *((term, MEATS["소고기"]) for term in ("소고기", "쇠고기", "소", "한우", "우육")),
        *((term, MEATS["돼지고기"]) for term in ("돼지고기", "돼지", "돈육")),
        *((term, MEATS["닭고기"]) for term in ("닭고기", "닭", "계육")),
        *((term, ALL_MEATS) for term in ("고기", "육류")),
        *((term, set()) for term in ("불고기", "콩고기", "물고기")),
        ("삼겹살", {"PORK-BELLY"}),
        ("베이컨", {"BACON"}),
    ],
)
def test_each_meat_is_excluded_on_its_own(term, expected):
    source = sample_data()
    assert {code for code in ALL_MEATS if source._blocked(code, {term})} == expected


@pytest.mark.parametrize("field", ["excludes", "allergens"])
def test_meat_conditions_reach_the_selected_recipe(field):
    assert "소고기" in names(build(dishes=["불고기"], **{field: ["돼지고기"]}))
    assert names(build(dishes=["치킨"], **{field: ["소고기"]})) == ["닭고기", "부침가루"]
    assert "베이컨" not in names(build(dishes=["파스타"], **{field: ["돼지"]}))
    assert build(dishes=["파스타"], mode="PREPARED", **{field: ["돼지"]}) is None
    assert "생크림" in names(build(dishes=["크림파스타"], **{field: ["아이스크림"]}))


@pytest.mark.parametrize("mode", ["COOK", "PREPARED"])
@pytest.mark.parametrize("card_type", CARDS)
def test_excluded_dish_is_never_selected(card_type, mode):
    recipes = sample_data().recipes
    for dish, recipe in recipes.items():
        built = build(card_type, mode, excludes=[dish])
        assert built["recipe"]["recipeId"] != "SAMPLE:" + recipe["id"], dish
    stews = {"SAMPLE:" + recipes[dish]["id"] for dish in ("김치찌개", "된장찌개")}
    assert build(card_type, mode, excludes=["찌개"])["recipe"]["recipeId"] not in stews


def test_excluded_dish_name_does_not_remove_other_dishes():
    assert build(dishes=["파스타"], excludes=["크림파스타"]) is not None
    assert build(dishes=["샐러드"], excludes=["감자샐러드"]) is not None
    assert all(
        build(dishes=[dish], excludes=["파스타"]) is None
        for dish in ("파스타", "크림파스타", "스파게티")
    )
    assert build(excludes=list(sample_data().recipes)) is None


@pytest.mark.parametrize("code,expected", [("  ", "집들이"), (" PARTY ", "PARTY"), (None, "집들이")])
def test_blank_situation_code_falls_back_to_the_situation(flow, code, expected):
    client, sessions, _ = flow
    path, cards = cards_for(client, "집들이 4명")
    with sessions.begin() as db:
        row = db.get(Shopping, path.rsplit("/", 1)[1])
        conditions = {**row.payload["conditions"], "situationCode": code}
        row.payload = {**row.payload, "conditions": conditions}
    response = accept(client, path, cards["DEFAULT"])
    assert response.status_code == 202, response.text
    assert snapshot_of(sessions, response)["eventContext"]["situationKey"] == expected
