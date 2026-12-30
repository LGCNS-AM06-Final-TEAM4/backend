# ruff: noqa: F811 - pytest fixtures shared with other test files
"""WBS 3.4.3: seasonings the user has at home are not bought."""

import asyncio
from copy import deepcopy
from types import SimpleNamespace

import pytest
from sqlalchemy import select

from app.models.combination import Combination
from app.services.combination_catalog import CatalogCandidateProvider
from app.services.combination_editor import CombinationError
from app.services.combination_models import CalculationInput
from app.services.generation_data import GenerationData, Ingredient, Source
from app.services.job_worker import run_one, without_owned
from app.services.preference_context import PreferenceContext
from app.services.quantity_policy import pantry_eligible
from app.services.seasoning_names import SAME_SEASONING, seasoning_names
from tests.generation_data_sample import source
from tests.test_generation_jobs import accept_sample, provider, repo, sample_snapshot  # noqa: F401
from tests.test_preference_context import preference_body  # noqa: F401


class Home:
    """A side source that only knows what the user has at home."""

    def __init__(self, body, *owned, error=None, delay=0):
        items = [{"seasoningId": key, "dictionaryVersion": "p1"} for key in owned]
        self.context = PreferenceContext.model_validate({**body, "pantry": {"items": items}})
        self.error, self.delay, self.calls = error, delay, 0

    async def preference(self, claim):
        self.calls += 1
        await asyncio.sleep(self.delay)
        if self.error:
            raise self.error
        return self.context

    async def prepare(self, claim, result, preference):
        assert preference is self.context


def eligible_snapshot(eligible=lambda line: True):
    """Rice and chicken. The salt of the sample is at home already, so it is left out here."""
    snapshot = deepcopy(sample_snapshot())
    calculation = snapshot["calculationInput"]
    owned = calculation["pantrySemanticIds"]
    lines = [x for x in calculation["recipe"]["ingredients"] if x["semanticId"] not in owned]
    calculation["recipe"]["ingredients"], calculation["pantrySemanticIds"] = lines, []
    for line in lines:
        line["pantryEligible"] = eligible(line)
    return snapshot, [line["semanticId"] for line in lines]


def saved(repo, job):
    assert repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"
    with repo.sessions() as db:
        row = db.scalar(select(Combination))
        return row.calculation, row.context


@pytest.mark.asyncio
async def test_owned_seasoning_is_not_bought_and_is_named_on_the_detail(repo, preference_body):
    snapshot, ids = eligible_snapshot()
    owned = next(key for key in ids if ids.count(key) == 1)
    line = next(x for x in snapshot["calculationInput"]["recipe"]["ingredients"] if x["semanticId"] == owned)
    job = accept_sample(repo, snapshot=snapshot)
    home = Home(preference_body, owned, "SEM-NOT-IN-THE-RECIPE")
    assert await run_one(repo, provider(), home)
    calculation, context = saved(repo, job)
    assert calculation["pantryExcludedIngredients"] == [{"lineId": line["lineId"], "semanticId": owned}]
    assert all(line["lineId"] not in item["recipeLineIds"] for item in calculation["items"])
    assert calculation["totalAmount"] < 7500 and home.calls == 1
    assert context["pantryLabels"] == {line["lineId"]: line["name"]}


@pytest.mark.asyncio
async def test_main_ingredient_is_bought_even_with_its_id_in_the_pantry(repo, preference_body):
    snapshot, ids = eligible_snapshot(lambda line: False)
    job = accept_sample(repo, snapshot=snapshot)
    assert await run_one(repo, provider(), Home(preference_body, *ids))
    assert saved(repo, job)[0]["totalAmount"] == 7500


@pytest.mark.asyncio
async def test_a_dish_of_owned_seasonings_only_is_still_bought(repo, preference_body):
    snapshot, ids = eligible_snapshot()
    job = accept_sample(repo, snapshot=snapshot)
    assert await run_one(repo, provider(), Home(preference_body, *ids))
    calculation, _ = saved(repo, job)
    assert calculation["totalAmount"] == 7500 and calculation["pantryExcludedIngredients"] == []


@pytest.mark.asyncio
@pytest.mark.parametrize("failure", ["unavailable", "slow"])
async def test_without_preferences_everything_is_bought(repo, preference_body, monkeypatch, failure):
    """A slow preference service must not use up the time of the main meal either."""
    monkeypatch.setattr("app.services.job_worker.PREFERENCE_TIMEOUT_SECONDS", 0.05)
    error = CombinationError(503, "PREFERENCE_CONTEXT_UNAVAILABLE") if failure == "unavailable" else None
    snapshot, ids = eligible_snapshot()
    job = accept_sample(repo, snapshot=snapshot)
    home = Home(preference_body, ids[0], error=error, delay=30 if failure == "slow" else 0)
    assert await run_one(repo, provider(), home)
    calculation, _ = saved(repo, job)
    assert calculation["totalAmount"] == 7500 and calculation["pantryExcludedIngredients"] == []


@pytest.mark.parametrize(("tags", "expected"), [
    (["CONTAINER"], True), (["CONTAINER", "CORE"], True), (["SUPPORT"], True), ([], True), (["CORE"], False),
])
def test_only_main_ingredients_are_always_bought(tags, expected):
    assert pantry_eligible(tags) is expected


def test_recipe_data_marks_the_seasoning():
    conditions = {"situation": "저녁", "dishes": ["돼지고기김치찌개"], "excludes": [], "allergens": []}
    built = GenerationData(Source.model_validate(source())).build(
        SimpleNamespace(type="DEFAULT"), conditions, "COOK")
    marked = {row["name"]: row["pantryEligible"] for row in built["recipe"]["ingredients"]}
    assert marked == {"돼지고기": False, "김치": False, "양파": True, "간장": True}


@pytest.mark.asyncio
@pytest.mark.parametrize(("home", "in_recipe", "excluded"), [
    ("들깨가루", "들깻가루", True), ("참깨", "통깨", True), ("들깨가루", "들기름", False), ("간장", "국간장", False),
])
async def test_another_name_of_an_owned_seasoning_is_not_bought(
    repo, preference_body, home, in_recipe, excluded
):
    """The pantry has one ID for a seasoning; the recipe uses the ID of its other name."""
    snapshot, ids = eligible_snapshot()
    other = next(key for key in ids if ids.count(key) == 1)
    job = accept_sample(repo, snapshot=snapshot)
    candidates = provider()
    candidates.ingredient_names = {"SEM-HOME": home, other: in_recipe}
    assert await run_one(repo, candidates, Home(preference_body, "SEM-HOME"))
    left_out = [row["semanticId"] for row in saved(repo, job)[0]["pantryExcludedIngredients"]]
    assert left_out == ([other] if excluded else [])


def test_another_name_never_removes_the_main_ingredient(preference_body):
    def line(key, eligible):
        return SimpleNamespace(semantic_id=key, pantry_eligible=eligible)

    calculation = CalculationInput("r", "c", "x", "1", None, 1, (line("B", False), line("C", True)),
                                   frozenset(), {})
    result = without_owned(calculation, Home(preference_body, "A").context, {"A": "참깨", "B": "통깨", "C": "소금"})
    kept = [x.semantic_id for x in result.ingredients
            if not (x.pantry_eligible and x.semantic_id in result.pantry_semantic_ids)]
    assert kept == ["B", "C"]


def test_the_worker_knows_the_names_of_the_recipe_file():
    row = Ingredient(name="들깨가루", words=[], productIds=["1"])
    assert CatalogCandidateProvider(None, "key", {"SEM-HOME": row}).ingredient_names == {"SEM-HOME": "들깨가루"}


def test_every_name_is_in_one_group():
    names = [name for group in SAME_SEASONING for name in group]
    assert len(names) == len(set(names))
    assert seasoning_names("통깨") == {"참깨", "깨", "통깨"} and seasoning_names("설탕") == {"설탕"}
