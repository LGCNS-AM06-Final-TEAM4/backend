"""Fictional recipes and products in the private data format. Nothing here is a real product."""

from copy import deepcopy

VERSION = "catalog-test"


def line(number, name, code, quantity=None, unit=None, *tags):
    return {
        "lineId": f"L{number}", "name": name, "semanticId": f"SEM-{code}",
        "quantity": quantity, "unit": unit, "tags": list(tags),
    }


def recipe(key, name, *lines, servings=2, popularity=1.0, auto=True, basis="SOURCE"):
    return {
        "recipeId": key, "name": name, "baseServings": servings, "servingsBasis": basis,
        "autoPick": auto, "popularity": popularity, "notPurchased": ["물"], "lines": list(lines),
    }


PRODUCTS = {  # id: (ingredient codes, name, quantity, unit, price, allergens)
    "0000101": (["PORK"], "시험 돼지고기 300g", "300", "g", 5000, ["PORK"]),
    "0000102": (["PORK"], "시험 돼지고기 모둠", None, None, 3000, ["PORK"]),
    "0000201": (["KIMCHI"], "시험 김치 500g", "500", "g", 6000, ["SHRIMP"]),
    "0000301": (["TOFU"], "시험 두부 300g", "300", "g", 1500, ["SOY"]),
    "0000401": (["ONION"], "시험 양파", None, None, 2000, []),
    "0000501": (["SOYSAUCE"], "시험 간장 우유맛", None, None, 2500, ["SOY", "MILK"]),
    "0000502": (["SOYSAUCE"], "시험 간장", "500", "ml", 4000, ["SOY"]),
    "0000503": (["SOYSAUCE"], "시험 간장 큰병", "900", "ml", 6000, ["SOY"]),
    "0000601": (["REDPEPPER", "YELLOWPEPPER"], "시험 파프리카 2입", "2", "ea", 3500, []),
    "0000701": (["PASTA"], "시험 파스타면 500g", "500", "g", 2800, ["WHEAT"]),
    "0000801": (["SALMON"], "시험 연어 200g", "200", "g", 9000, []),
}
NAMES = {
    "PORK": ("돼지고기", ["고기"]), "KIMCHI": ("김치", []), "TOFU": ("두부", []),
    "ONION": ("양파", []), "SOYSAUCE": ("간장", []), "REDPEPPER": ("빨강파프리카", []),
    "YELLOWPEPPER": ("노랑파프리카", []), "PASTA": ("파스타면", []), "SALMON": ("연어", ["해산물"]),
}
SOY_SAUCE = ("간장", "SOYSAUCE", None, None, "CONTAINER")
RECIPES = [
    recipe(
        "R-STEW", "돼지고기김치찌개", line(1, "돼지고기", "PORK", "200", "g", "CORE"),
        line(2, "김치", "KIMCHI", "300", "g", "CORE"), line(3, "양파", "ONION"),
        line(4, *SOY_SAUCE), popularity=9,
    ),
    recipe("R-TOFU-STEW", "두부김치찌개", line(1, "두부", "TOFU", "300", "g", "CORE"),
           line(2, "김치", "KIMCHI", None, None, "CORE")),
    recipe("R-PASTA", "파프리카파스타", line(1, "파스타면", "PASTA", "240", "g", "CORE"),
           line(2, "빨강파프리카", "REDPEPPER", "1", "ea"),
           line(3, "노랑파프리카", "YELLOWPEPPER", "2", "ea"), servings=3, popularity=5),
    recipe("R-SALMON", "연어구이", line(1, "연어", "SALMON", "200", "g", "CORE"),
           line(2, *SOY_SAUCE), popularity=7),
    recipe("R-JAM", "양파잼", line(1, "양파", "ONION", None, None, "SUPPORT"), auto=False),
]


def source():
    return deepcopy({
        "formatVersion": "generation-data-v1", "catalogVersion": VERSION, "recipes": RECIPES,
        "ingredients": {
            f"SEM-{code}": {
                "name": name, "words": words,
                "productIds": [key for key, row in PRODUCTS.items() if code in row[0]],
            }
            for code, (name, words) in NAMES.items()
        },
        "products": {
            key: {"name": name, "quantity": quantity, "unit": unit, "allergenCodes": allergens}
            for key, (_, name, quantity, unit, _, allergens) in PRODUCTS.items()
        },
        "situations": [{"title": "비 오는 날 별미", "recipeIds": ["R-SALMON", "R-JAM"]}],
        "sourceRecipes": 7, "excludedRecipes": {"INGREDIENT_NOT_LINKED": 2},
    })


def catalog_items(ingredient):
    """What CAT-I02 returns for ingredient=<name>, cheapest first."""
    codes = {code for code, (name, _) in NAMES.items() if name == ingredient}
    rows = [
        {
            "productId": key, "name": name, "semanticId": None,
            "ingredients": [{"semanticId": f"SEM-{c}", "name": NAMES[c][0]} for c in linked],
            "allergens": [
                {"allergenCode": a, "relationType": "CONTAINS", "verificationStatus": "UNVERIFIED"}
                for a in allergens
            ],
            "price": price, "discountPrice": price, "saleStatus": "ON_SALE", "soldOut": False,
            "imageUrls": [], "categoryId": "vegetable", "catalogVersion": VERSION,
            "sourceRevision": "0",
        }
        for key, (linked, name, _, _, price, allergens) in PRODUCTS.items()
        if codes & set(linked)
    ]
    return sorted(rows, key=lambda row: (row["discountPrice"], row["productId"]))


def catalog_batch(ids):
    """What Catalog returns for product IDs. It has no ingredient links: those are in the file."""
    rows = {
        row["productId"]: {**row, "ingredients": []}
        for name, _ in NAMES.values() for row in catalog_items(name)
    }
    return {
        "items": [rows[key] for key in ids if key in rows],
        "notFoundIds": [key for key in ids if key not in rows],
    }
