"""What each quantity policy buys, and what it must refuse to buy."""

import asyncio
from decimal import Decimal
from itertools import permutations

import pytest

from app.services.combination_calculator import calculate_combination, merge_same_product
from app.services.combination_catalog import SampleCandidateProvider
from app.services.combination_models import (
    CalculationInputError,
    PackageSpec,
    parse_calculation_input,
)
from app.services.edit_catalog import normalize_allergy_codes
from app.services.quantity_policy import DEFAULT_POLICY, POLICIES
from tests.generation_data_sample import NAMES, PRODUCTS, VERSION, catalog_items, line


def data(*lines, policy=None, avoid=None, headcount=2):
    value = {
        "requestId": "r", "eventCardId": "c", "catalogVersion": VERSION, "headcount": headcount,
        "recipe": {
            "recipeId": "R", "baseServings": 2,
            "ingredients": [{**row, "pantryEligible": False} for row in lines],
        },
        "pantrySemanticIds": [],
        "packageSpecs": {
            key: {
                "semanticId": f"SEM-{codes[0]}", "quantity": quantity, "unit": unit,
                "otherSemanticIds": [f"SEM-{code}" for code in codes[1:]], "verified": True,
            }
            for key, (codes, _, quantity, unit, _, _) in PRODUCTS.items() if unit
        },
    }
    if policy:
        value["quantityPolicy"] = policy
    if avoid:
        value["avoid"] = {"allergenCodes": [], "terms": [], **avoid}
    return value


def responses(change=lambda row: row):
    return {
        f"SEM-{code}": {"httpStatus": 200, "body": {
            "success": True, "error": None,
            "data": {"items": [change(row) for row in catalog_items(name)]},
        }}
        for code, (name, _) in NAMES.items()
    }


def calculate(*lines, change=lambda row: row, **options):
    request = parse_calculation_input(data(*lines, **options))
    return asyncio.run(calculate_combination(request, SampleCandidateProvider(responses(change))))


PORK = line(1, "돼지고기", "PORK", "200", "g", "CORE")
PORK_UNKNOWN = line(1, "돼지고기", "PORK", None, None, "CORE")
ONION_MINOR = line(2, "양파", "ONION", None, None, "SUPPORT")
ONION = line(2, "양파", "ONION")
SOY_SAUCE = line(3, "간장", "SOYSAUCE", None, None, "CONTAINER")


def test_default_computes_first_and_buys_one_unit_only_when_it_cannot():
    result = calculate(PORK, ONION, SOY_SAUCE, headcount=4)
    items = {row["semanticId"]: row for row in result["items"]}
    assert (result["status"], result["quantityPolicy"]) == ("SUCCEEDED", DEFAULT_POLICY)
    # 400 g needs two 300 g packages, although a cheaper product without a size exists.
    pork = items["SEM-PORK"]
    assert (pork["productId"], pork["quantity"], pork["amount"]) == ("0000101", 2, 10000)
    assert (pork["quantityBasis"], pork["doseVerified"]) == ("CALCULATED", True)
    onion = items["SEM-ONION"]
    assert (onion["quantity"], onion["requiredQuantity"], onion["requiredUnit"]) == (1, None, None)
    assert (onion["quantityBasis"], onion["doseVerified"]) == ("ONE_SALES_UNIT_UNCONVERTED", False)
    assert items["SEM-SOYSAUCE"]["quantityBasis"] == "ONE_SALES_UNIT_CONTAINER"
    assert items["SEM-SOYSAUCE"]["productId"] == "0000501"  # cheapest one
    assert result["totalAmount"] == 10000 + 2000 + 2500


@pytest.mark.parametrize(
    ("policy", "lines", "code"),
    [
        ("ONE_SALES_UNIT", (PORK_UNKNOWN, ONION, SOY_SAUCE), None),
        ("CALCULATED_ONLY", (PORK, SOY_SAUCE), None),
        ("CALCULATED_ONLY", (PORK, ONION_MINOR), "QUANTITY_UNKNOWN"),
        ("SUPPORT_LIST", (PORK, ONION_MINOR, SOY_SAUCE), None),
        ("SUPPORT_LIST", (PORK, ONION), "QUANTITY_UNKNOWN"),
        ("CORE_CALCULATED", (PORK, ONION, SOY_SAUCE), None),
        ("CORE_CALCULATED", (PORK_UNKNOWN, ONION), "QUANTITY_UNKNOWN"),
    ],
)
def test_policies_differ_only_in_what_may_become_one_unit(policy, lines, code):
    result = calculate(*lines, policy=policy)
    assert result["quantityPolicy"] == policy
    assert [row["code"] for row in result["unresolved"]] == ([code] if code else [])
    assert result["status"] == ("PARTIAL" if code else "SUCCEEDED")


@pytest.mark.parametrize("policy", POLICIES)
def test_no_policy_fills_in_missing_links_products_or_prices(policy):
    unmapped = calculate({**SOY_SAUCE, "semanticId": None}, policy=policy)
    no_price = calculate(SOY_SAUCE, policy=policy, change=lambda row: {**row, "discountPrice": None})
    sold_out = calculate(
        SOY_SAUCE, policy=policy, change=lambda row: {**row, "saleStatus": "SOLD_OUT", "soldOut": True}
    )
    other = calculate(SOY_SAUCE, policy=policy, change=lambda row: {**row, "ingredients": []})
    codes = [r["unresolved"][0]["code"] for r in (unmapped, no_price, sold_out, other)]
    assert codes == ["INGREDIENT_UNMAPPED"] + ["NO_SELECTABLE_CANDIDATES"] * 3
    for result in (unmapped, no_price, sold_out, other):
        assert result["items"] == [] and result["totalAmount"] is None


def test_amount_from_an_average_weight_is_not_reported_as_verified():
    result = calculate(line(1, "두부", "TOFU", "355", "g", "ESTIMATED"))
    item = result["items"][0]
    assert (item["quantity"], item["requiredQuantity"]) == (2, "355")
    assert (item["quantityBasis"], item["doseVerified"]) == ("ESTIMATED_WEIGHT", False)


def test_one_product_for_two_ingredients_is_counted_together():
    red, yellow = line(1, "빨강파프리카", "REDPEPPER", "1", "ea"), line(
        2, "노랑파프리카", "YELLOWPEPPER", "2", "ea"
    )
    result = calculate(red, yellow)
    [item] = result["items"]
    # Three peppers need two packs of two, not one pack for each color.
    assert (item["requiredQuantity"], item["quantity"], item["amount"]) == ("3", 2, 7000)
    assert item["recipeLineIds"] == ["L1", "L2"] and result["itemCount"] == 1
    [estimated] = calculate(red, {**yellow, "tags": ["ESTIMATED"]})["items"]
    assert (estimated["quantityBasis"], estimated["doseVerified"]) == ("ESTIMATED_WEIGHT", False)
    [mixed] = calculate(red, {**yellow, "quantity": None, "unit": None})["items"]
    assert (mixed["quantity"], mixed["requiredQuantity"], mixed["doseVerified"]) == (1, "1", False)
    assert mixed["quantityBasis"] == "KNOWN_AMOUNT_ONLY"


def test_shared_product_does_not_depend_on_the_input_order():
    results = []
    for amounts in permutations(("2", None, "2")):
        items = [
            {"productId": "P", "semanticId": f"SEM-{n}", "recipeLineIds": [f"L{n}"],
             "requiredQuantity": amount, "requiredUnit": amount and "ea",
             "quantity": 1, "unitPrice": 3500, "amount": 3500, "doseVerified": bool(amount),
             "quantityBasis": "CALCULATED" if amount else "ONE_SALES_UNIT_UNCONVERTED"}
            for n, amount in enumerate(amounts)
        ]
        [item] = merge_same_product(items, {"P": PackageSpec(frozenset(), Decimal(2), "ea", True)})
        results.append((item["quantity"], item["requiredQuantity"], item["amount"],
                        item["quantityBasis"], item["doseVerified"]))
    assert set(results) == {(2, "4", 7000, "KNOWN_AMOUNT_ONLY", False)}


def test_an_unknown_line_keeps_the_packages_for_the_known_amount():
    known, unknown = line(1, "김치", "KIMCHI", "300", "g"), line(2, "김치", "KIMCHI")
    for lines in ((known, unknown), (unknown, known)):
        [item] = calculate(*lines, headcount=4)["items"]
        assert (item["quantity"], item["requiredQuantity"], item["requiredUnit"]) == (2, "600", "g")
        assert (item["quantityBasis"], item["doseVerified"]) == ("KNOWN_AMOUNT_ONLY", False)
    strict = calculate(known, unknown, policy="CALCULATED_ONLY")
    assert strict["unresolved"][0]["code"] == "QUANTITY_UNKNOWN"


@pytest.mark.parametrize("policy", POLICIES)
def test_missing_package_size_is_an_error_under_every_policy(policy):
    result = calculate(line(1, "양파", "ONION", "200", "g", "SUPPORT"), policy=policy)
    assert result["items"] == [] and result["totalAmount"] is None
    assert result["unresolved"][0]["code"] == "PACKAGE_SIZE_MISSING"
    assert result["candidateExclusions"][0]["codes"] == ["PACKAGE_SPEC_UNVERIFIED"]


def test_an_amount_in_another_unit_than_the_package_is_one_unit():
    # The package size is known (300 g); "one piece" cannot be converted to it.
    [item] = calculate(line(1, "두부", "TOFU", "1", "ea"))["items"]
    assert (item["quantity"], item["requiredQuantity"]) == (1, None)
    assert item["quantityBasis"] == "ONE_SALES_UNIT_UNCONVERTED"


@pytest.mark.parametrize("term", ["갑각류", "새우", "게", "CRUSTACEAN"])
def test_group_only_allergen_label_is_a_conflict(term):
    def label(row):
        return {**row, "allergens": [{"allergenCode": "CRUSTACEAN"}]}

    codes = sorted(normalize_allergy_codes([term]))
    result = calculate(SOY_SAUCE, avoid={"allergenCodes": codes}, change=label)
    assert result["items"] == []
    assert "ALLERGEN_CONFLICT" in result["candidateExclusions"][0]["codes"]


def test_allergen_groups_do_not_add_unrelated_members():
    assert normalize_allergy_codes(["새우"]) == {"SHRIMP", "CRUSTACEAN"}
    assert {"SHRIMP", "CRAB"} <= normalize_allergy_codes(["CRUSTACEAN"])
    assert "GOAT_MILK_POWDER" in normalize_allergy_codes(["우유"])
    assert "NUTS" in normalize_allergy_codes(["호두"])
    assert "WALNUT" not in normalize_allergy_codes(["아몬드"])


def test_allergens_and_exclusions_remove_products():
    result = calculate(SOY_SAUCE, avoid={"allergenCodes": ["MILK"]})
    assert result["items"][0]["productId"] == "0000502"
    assert result["allergyAssessment"] == "DECLARED_LABELS_ONLY"
    assert result["candidateExclusions"][0]["codes"][0] == "ALLERGEN_CONFLICT"
    named = calculate(SOY_SAUCE, avoid={"terms": ["우유"]})
    assert named["items"][0]["productId"] == "0000502"
    none_left = calculate(SOY_SAUCE, avoid={"allergenCodes": ["SOY"]})
    assert none_left["unresolved"][0]["code"] == "NO_SELECTABLE_CANDIDATES"

    def unlabeled(row):
        return {key: value for key, value in row.items() if key != "allergens"}

    missing = calculate(SOY_SAUCE, avoid={"allergenCodes": ["MILK"]}, change=unlabeled)
    assert missing["items"] == []


@pytest.mark.parametrize(
    "change",
    [
        {"quantityPolicy": "ANYTHING"},
        {"avoid": {"terms": []}},
        {"avoid": {"allergenCodes": "MILK", "terms": []}},
        {"recipe": {"recipeId": "R", "baseServings": 2, "ingredients": [
            {**PORK, "pantryEligible": False, "tags": "CORE"}
        ]}},
    ],
)
def test_invalid_policy_inputs_are_rejected(change):
    with pytest.raises(CalculationInputError):
        parse_calculation_input({**data(PORK), **change})


@pytest.mark.parametrize("value", ["ab", None, 1, {}, [""]])
def test_other_semantic_ids_must_be_an_array_of_ids(value):
    request = data(PORK)
    request["packageSpecs"]["0000101"]["otherSemanticIds"] = value
    with pytest.raises(CalculationInputError):
        parse_calculation_input(request)


def buy_labeled_only(term, code):
    """Buy a product whose name has no nut in it and whose only label is the code."""
    def label(row):
        return {**row, "allergens": [{"allergenCode": code}]}

    codes = sorted(normalize_allergy_codes([term]))
    return calculate(SOY_SAUCE, avoid={"allergenCodes": codes, "terms": [term]}, change=label)


@pytest.mark.parametrize("code", [
    "NUTS", "ALMOND", "WALNUT", "CASHEW", "PINE_NUT", "PISTACHIO", "HAZELNUT", "MACADAMIA", "PEANUT",
])
def test_nuts_condition_blocks_every_nut_label(code):
    result = buy_labeled_only("견과류", code)
    assert result["items"] == []
    assert "ALLERGEN_CONFLICT" in result["candidateExclusions"][0]["codes"]


def test_a_single_nut_condition_does_not_block_other_nuts():
    assert normalize_allergy_codes(["아몬드"]) == {"ALMOND", "NUTS"}
    assert buy_labeled_only("아몬드", "ALMOND")["items"] == []
    for code in ("WALNUT", "PISTACHIO", "PEANUT"):
        assert len(buy_labeled_only("아몬드", code)["items"]) == 1


KIMCHI_GRAMS = line(1, "김치", "KIMCHI", "2000", "g")
KIMCHI_PIECE = line(2, "김치", "KIMCHI", "1", "ea")


def buy_kimchi(*lines, piece_product, policy=None):
    """500 g for 6,000 won and, if asked, a cheaper product sold by the piece."""
    value, supplied = data(*lines, policy=policy), responses()
    if piece_product:
        items = supplied["SEM-KIMCHI"]["body"]["data"]["items"]
        items.append({**items[0], "productId": "0000202", "discountPrice": 1000})
        value["packageSpecs"]["0000202"] = {
            "semanticId": "SEM-KIMCHI", "quantity": "1", "unit": "ea", "verified": True,
        }
    request = parse_calculation_input(value)
    return asyncio.run(calculate_combination(request, SampleCandidateProvider(supplied)))


@pytest.mark.parametrize("policy", POLICIES)
def test_grams_and_pieces_of_one_ingredient_are_both_bought(policy):
    for lines in permutations((KIMCHI_GRAMS, KIMCHI_PIECE)):
        result = buy_kimchi(*lines, piece_product=True, policy=policy)
        assert (result["status"], result["totalAmount"]) == ("SUCCEEDED", 25000)
        bought = {
            row["productId"]: (row["quantity"], row["requiredQuantity"], row["requiredUnit"],
                               row["recipeLineIds"], row["quantityBasis"], row["doseVerified"])
            for row in result["items"]
        }
        assert bought == {
            "0000201": (4, "2000", "g", ["L1"], "CALCULATED", True),
            "0000202": (1, "1", "ea", ["L2"], "CALCULATED", True),
        }


def test_an_amount_no_package_can_be_compared_with_adds_one_package():
    for lines in permutations((KIMCHI_GRAMS, KIMCHI_PIECE)):
        [item] = buy_kimchi(*lines, piece_product=False)["items"]
        # Four packages for 2,000 g and one more for the piece.
        assert (item["quantity"], item["amount"], item["requiredQuantity"]) == (5, 30000, "2000")
        assert (item["quantityBasis"], item["doseVerified"]) == ("KNOWN_AMOUNT_ONLY", False)
        assert sorted(item["recipeLineIds"]) == ["L1", "L2"]
        assert "extraPackage" not in item
    strict = buy_kimchi(KIMCHI_GRAMS, KIMCHI_PIECE, piece_product=False, policy="CALCULATED_ONLY")
    assert strict["unresolved"][0]["code"] == "INGREDIENT_UNIT_MISMATCH"
    assert (strict["items"], strict["totalAmount"]) == ([], None)


def test_the_added_package_is_the_cheapest_product():
    # 2,000 g costs less as one big package; the piece then needs only one small package.
    value, supplied = data(KIMCHI_GRAMS, KIMCHI_PIECE), responses()
    items = supplied["SEM-KIMCHI"]["body"]["data"]["items"]
    items.append({**items[0], "productId": "0000203", "discountPrice": 20000})
    value["packageSpecs"]["0000203"] = {
        "semanticId": "SEM-KIMCHI", "quantity": "2000", "unit": "g", "verified": True,
    }
    result = asyncio.run(calculate_combination(
        parse_calculation_input(value), SampleCandidateProvider(supplied)
    ))
    bought = {row["productId"]: (row["quantity"], row["quantityBasis"]) for row in result["items"]}
    assert bought == {
        "0000203": (1, "CALCULATED"), "0000201": (1, "ONE_SALES_UNIT_UNCONVERTED"),
    }
    assert result["totalAmount"] == 26000


def test_an_unknown_line_only_marks_one_of_the_products():
    unknown = line(3, "김치", "KIMCHI")
    result = buy_kimchi(KIMCHI_GRAMS, KIMCHI_PIECE, unknown, piece_product=True)
    basis = {row["productId"]: (row["quantity"], row["quantityBasis"]) for row in result["items"]}
    assert basis == {"0000201": (4, "CALCULATED"), "0000202": (1, "KNOWN_AMOUNT_ONLY")}


def test_shared_product_keeps_an_amount_in_another_unit():
    red = line(1, "빨강파프리카", "REDPEPPER", "2", "ea")
    yellow = line(2, "노랑파프리카", "YELLOWPEPPER", "200", "g")
    for lines in permutations((red, yellow)):
        [item] = calculate(*lines)["items"]
        assert (item["quantity"], item["requiredQuantity"], item["amount"]) == (2, "2", 7000)
        assert item["quantityBasis"] == "KNOWN_AMOUNT_ONLY"


class ChangingProvider:
    """The shared pepper product changes after some requests, as if Catalog was updated."""

    def __init__(self, change, after):
        self.old, self.new = responses(), responses(lambda row: {**row, **change})
        self.after, self.calls = after, 0

    async def candidates(self, semantic_id, name):
        self.calls += 1
        supplied = self.new if self.after(self.calls) else self.old
        return await SampleCandidateProvider(supplied).candidates(semantic_id, name)


PEPPERS = (
    line(1, "빨강파프리카", "REDPEPPER", "2", "ea"),
    line(2, "노랑파프리카", "YELLOWPEPPER", "2", "ea"),
)


@pytest.mark.parametrize("change", [{"discountPrice": 9000}, {"sourceRevision": "7"}])
def test_product_changed_between_ingredients_is_fetched_again(change):
    provider = ChangingProvider(change, after=lambda call: call > 1)
    result = asyncio.run(calculate_combination(parse_calculation_input(data(*PEPPERS)), provider))
    [item] = result["items"]
    assert (result["status"], provider.calls, item["quantity"]) == ("SUCCEEDED", 4, 2)
    assert item["unitPrice"] == change.get("discountPrice", 3500)
    assert item["amount"] == result["totalAmount"] == item["unitPrice"] * 2
    assert item["sourceRevision"] == change.get("sourceRevision", "0")


@pytest.mark.parametrize("change", [{"discountPrice": 9000}, {"sourceRevision": "7"}])
def test_product_that_keeps_changing_fails(change):
    provider = ChangingProvider(change, after=lambda call: call % 2 == 0)
    result = asyncio.run(calculate_combination(parse_calculation_input(data(*PEPPERS)), provider))
    assert (result["status"], result["items"], result["totalAmount"]) == ("FAILED", [], None)
    assert result["error"]["code"] == "CATALOG_PRODUCT_CHANGED"
    assert provider.calls == 4


def test_unchanged_products_are_fetched_once():
    provider = ChangingProvider({}, after=lambda call: False)
    asyncio.run(calculate_combination(parse_calculation_input(data(*PEPPERS)), provider))
    assert provider.calls == 2
