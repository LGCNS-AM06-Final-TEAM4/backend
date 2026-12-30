"""#144: CMB-011 pure response assembly using #128 fixtures, no DB/HTTP/Order."""

import asyncio
import json
import subprocess
import sys
from copy import deepcopy
from pathlib import Path

import pytest

from app.services.combination_calculator import calculate_combination
from app.services.combination_catalog import SampleCandidateProvider
from app.services.combination_detail import (
    DetailAssemblyError,
    assemble_combination_detail,
    parse_detail_inputs,
)
from app.services.combination_models import parse_calculation_input

ROOT = Path(__file__).parents[1]
FIXTURES = ROOT / "tests/fixtures/combination"


@pytest.fixture
def inputs():
    calculated = json.loads((FIXTURES / "expected.json").read_text(encoding="utf-8"))
    display = json.loads((FIXTURES / "detail_context.json").read_text(encoding="utf-8"))
    return calculated, display["context"], display["products"]


def assemble(inputs):
    calculation, raw_context, raw_products = inputs
    context, products = parse_detail_inputs(raw_context, raw_products)
    return assemble_combination_detail(calculation, context, products)


def test_actual_calculator_fixture_produces_7500_detail(inputs):
    fixture = json.loads((FIXTURES / "sample.json").read_text(encoding="utf-8"))
    calculated = asyncio.run(
        calculate_combination(
            parse_calculation_input(fixture["calculationInput"]),
            SampleCandidateProvider(fixture["catalogResponses"]),
        )
    )
    assert calculated == inputs[0]
    output = assemble((calculated, inputs[1], inputs[2])).response.model_dump(mode="json")
    assert output == {
        "combinationId": "combination-sample-001",
        "title": "가상 레시피 조합",
        "imageUrl": None,
        "saved": False,
        "version": 1,
        "draftSavedAt": "2026-12-23T01:00:00Z",
        "itemCount": 2,
        "totalAmount": 7500,
        "soldOutCount": 0,
        "sliderLevel": 0,
        "sliderLevels": inputs[1]["sliderLevels"],
        "sideRecommendations": [],
        "recommendationGeneration": None,
        "mainItems": [
            {
                "itemId": "item-rice",
                "productId": "0001002",
                "skuId": None,
                "name": "가상 쌀 250g",
                "imageUrl": None,
                "price": 1300,
                "discountPrice": 1000,
                "quantity": 3,
                "amount": 3000,
                "soldOut": False,
                "warnings": [],
                "allergyNames": [],
            },
            {
                "itemId": "item-chicken",
                "productId": "0002001",
                "skuId": None,
                "name": "가상 닭고기 500g",
                "imageUrl": None,
                "price": 6000,
                "discountPrice": 4500,
                "quantity": 1,
                "amount": 4500,
                "soldOut": False,
                "warnings": [],
                "allergyNames": [],
            },
        ],
        "sideItems": [],
        "excludedItems": [],
        "pantryExcludedIngredients": ["소금"],
    }


def test_current_price_replaces_generation_quote_without_changing_quantity(inputs):
    inputs[2][0]["discountPrice"] = 1200
    result = assemble(inputs).response
    assert result.totalAmount == 8100
    assert result.mainItems[0].quantity == 3 and result.mainItems[0].amount == 3600
    assert result.mainItems[0].productId == "0001002"
    assert result.sliderLevels[0].totalAmount == 7500  # precomputed snapshot, not reranked


def test_sold_out_line_is_visible_but_not_in_total(inputs):
    inputs[2][0].update(saleStatus="SOLD_OUT", soldOut=True)
    result = assemble(inputs).response
    assert result.totalAmount == 4500 and result.soldOutCount == 1 and result.itemCount == 2
    assert result.mainItems[0].quantity == 3 and result.mainItems[0].amount == 3000
    assert result.mainItems[0].soldOut is True  # count lines, not the three purchase packs


def test_all_sold_out_is_known_zero_not_unknown_price(inputs):
    for product in inputs[2]:
        product.update(saleStatus="SOLD_OUT", soldOut=True)
    result = assemble(inputs).response
    assert result.totalAmount == 0 and result.soldOutCount == 2 and result.itemCount == 2


def test_roles_are_provided_and_excluded_items_do_not_count(inputs):
    inputs[1]["items"][1]["role"] = "SIDE"
    output = assemble(inputs).response
    assert len(output.mainItems) == len(output.sideItems) == 1 and output.totalAmount == 7500
    inputs[1]["items"][1]["excluded"] = True
    inputs[1]["sliderLevels"][0]["includedItemIds"] = ["item-rice"]
    inputs[1]["sliderLevels"][0]["totalAmount"] = 3000
    inputs[2][1].update(saleStatus="SOLD_OUT", soldOut=True)
    output = assemble(inputs).response
    assert output.itemCount == 1 and output.totalAmount == 3000 and output.soldOutCount == 0
    assert output.sideItems == [] and output.excludedItems[0].itemId == "item-chicken"


@pytest.mark.parametrize("status", ["PARTIAL", "FAILED", "RUNNING", "CANCELED"])
def test_unfinished_calculation_cannot_be_a_completed_detail(inputs, status):
    inputs[0]["status"] = status
    with pytest.raises(DetailAssemblyError, match="CALCULATION_NOT_COMPLETE"):
        assemble(inputs)


def test_unresolved_or_error_cannot_hide_behind_succeeded(inputs):
    for patch in (
        {"unresolved": [{"code": "NO_CANDIDATES"}]},
        {"error": {"code": "CATALOG_DATA_NOT_READY"}},
    ):
        changed = deepcopy(inputs)
        changed[0].update(patch)
        with pytest.raises(DetailAssemblyError, match="CALCULATION_NOT_COMPLETE"):
            assemble(changed)


def test_empty_success_cannot_be_detail(inputs):
    inputs[0].update(items=[], itemCount=0, totalAmount=0)
    with pytest.raises(DetailAssemblyError, match="CALCULATION_EMPTY"):
        assemble(inputs)


def test_unknown_price_is_not_list_price_or_generation_price_fallback(inputs):
    inputs[2][0]["discountPrice"] = None
    with pytest.raises(DetailAssemblyError) as error:
        assemble(inputs)
    assert error.value.code == "CURRENT_PRICE_UNKNOWN" and error.value.product_id == "0001002"


def test_known_zero_selling_price_and_missing_list_price_are_distinct(inputs):
    inputs[2][0].update(discountPrice=0, price=None)
    result = assemble(inputs).response
    assert result.totalAmount == 4500 and result.mainItems[0].amount == 0
    assert result.mainItems[0].price is None


@pytest.mark.parametrize(
    "patch,code",
    [
        ({"saleStatus": "UNKNOWN", "soldOut": None}, "CURRENT_SALE_STATUS_UNKNOWN"),
        ({"saleStatus": "ON_SALE", "soldOut": None}, "CURRENT_SALE_STATUS_UNKNOWN"),
        ({"saleStatus": "ON_SALE", "soldOut": True}, "CURRENT_SALE_STATUS_CONFLICT"),
        ({"saleStatus": "SOLD_OUT", "soldOut": False}, "CURRENT_SALE_STATUS_CONFLICT"),
    ],
)
def test_unknown_or_conflicting_sale_status_is_not_inferred(inputs, patch, code):
    inputs[2][0].update(patch)
    with pytest.raises(DetailAssemblyError, match=code):
        assemble(inputs)


def test_allergy_review_is_separate_from_price_and_existing_warnings(inputs):
    inputs[2][0]["warnings"] = ["ALLERGY", "CANNOT_EAT", "ALLERGY"]
    inputs[2][0]["allergyNames"] = ["땅콩", "우유", "땅콩"]
    result = assemble(inputs)
    assert result.response.totalAmount == 7500
    assert result.response.mainItems[0].warnings == ["ALLERGY", "CANNOT_EAT"]
    assert result.response.mainItems[0].allergyNames == ["땅콩", "우유"]
    assert result.response.mainItems[1].allergyNames == []
    assert [issue.code for issue in result.review_issues] == ["ALLERGY_NOT_VERIFIED"] * 2
    assert "allergyChecked" not in result.response.mainItems[0].model_dump()
    inputs[2][0]["allergyChecked"] = True
    assert len(assemble(inputs).review_issues) == 1


def test_allergy_names_cleared_without_allergy_warning_and_legacy_input_defaults_empty(inputs):
    # Legacy input omits allergyNames key entirely -> defaults safely to []
    assert "allergyNames" not in inputs[2][0]
    assert assemble(inputs).response.mainItems[0].allergyNames == []

    # Non-allergy warning only -> stale allergyNames are never exposed
    inputs[2][0]["warnings"] = ["CANNOT_EAT"]
    inputs[2][0]["allergyNames"] = ["땅콩"]
    result = assemble(inputs).response
    assert result.mainItems[0].warnings == ["CANNOT_EAT"]
    assert result.mainItems[0].allergyNames == []


def test_missing_duplicate_current_product_and_exact_sku_match(inputs):
    for transform, code in (
        (lambda rows: rows[:1], "CURRENT_PRODUCT_MISSING"),
        (lambda rows: rows + [deepcopy(rows[0])], "CURRENT_PRODUCT_DUPLICATE"),
    ):
        changed = deepcopy(inputs)
        changed[2][:] = transform(changed[2])
        with pytest.raises(DetailAssemblyError, match=code):
            assemble(changed)
    inputs[1]["items"][0]["skuId"] = "sku-01"
    with pytest.raises(DetailAssemblyError, match="CURRENT_PRODUCT_MISSING"):
        assemble(inputs)
    inputs[2][0]["skuId"] = "sku-01"
    assert assemble(inputs).response.mainItems[0].skuId == "sku-01"


@pytest.mark.parametrize(
    "field,value",
    [
        ("productId", 1002),
        ("quantity", True),
        ("quantity", 1.5),
        ("quantity", 0),
        ("unitPrice", True),
        ("amount", 1),
    ],
)
def test_invalid_generation_snapshot_is_rejected(inputs, field, value):
    inputs[0]["items"][0][field] = value
    with pytest.raises(DetailAssemblyError, match="CALCULATION_INVALID"):
        assemble(inputs)


def test_assignment_slider_and_pantry_reference_checks(inputs):
    cases = []
    changed = deepcopy(inputs)
    changed[1]["items"][1]["itemId"] = "item-rice"
    cases.append((changed, "ITEM_ASSIGNMENT_MISMATCH"))
    changed = deepcopy(inputs)
    changed[1]["sliderLevels"][0]["includedItemIds"] = ["unknown-item"]
    cases.append((changed, "SLIDER_SNAPSHOT_INVALID"))
    changed = deepcopy(inputs)
    changed[1]["pantryLabels"] = {}
    cases.append((changed, "PANTRY_LABEL_MISSING"))
    for changed, code in cases:
        with pytest.raises(DetailAssemblyError, match=code):
            assemble(changed)


@pytest.mark.parametrize(
    "patch",
    [
        {"productId": 1002},
        {"discountPrice": True},
        {"discountPrice": -1},
        {"discountPrice": 1.5},
        {"soldOut": "false"},
        {"allergyChecked": None},
        {"warnings": ["SAFE"]},
        {"allergyNames": "땅콩"},
        {"allergyNames": [123]},
        {"allergyNames": ["  "]},
    ],
)
def test_current_snapshot_types_are_strict(inputs, patch):
    inputs[2][0].update(patch)
    with pytest.raises(DetailAssemblyError, match="DETAIL_INPUT_INVALID"):
        assemble(inputs)


def test_no_mutation_and_stable_item_ids(inputs):
    before = deepcopy(inputs)
    first = assemble(inputs)
    second = assemble(inputs)
    assert first == second and inputs == before
    first.response.sliderLevels[0].includedItemIds.clear()
    first.response.mainItems[0].warnings.append("ALLERGY")
    first.response.mainItems[0].allergyNames.append("땅콩")
    assert inputs == before


@pytest.mark.parametrize(
    "case,total,exit_code",
    [
        ("unchanged", 7500, 0),
        ("price-change", 8100, 0),
        ("sold-out", 4500, 0),
        ("unknown-price", None, 2),
        ("allergy-unverified", 7500, 0),
    ],
)
def test_preview_command(case, total, exit_code):
    result = subprocess.run(
        [sys.executable, str(ROOT / "scripts/preview_combination_detail.py"), "--case", case],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    assert result.returncode == exit_code, result.stderr
    output = json.loads(result.stdout)
    if total is None:
        assert output["error"]["code"] == "CURRENT_PRICE_UNKNOWN"
    else:
        assert output["response"]["totalAmount"] == total
