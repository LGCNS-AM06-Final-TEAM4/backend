"""Real recipes for generation, read from a private file that never enters this repository.

The file joins recipes, reviewed ingredient names and package sizes for one Catalog version. Format
and build steps: docs/generation-data.md. Products and prices always come from Catalog at run time.
"""

import json
import math
from collections import defaultdict
from decimal import Decimal
from functools import lru_cache
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.services.card_jobs import TYPES
from app.services.combination_catalog import CatalogCandidateProvider
from app.services.edit_catalog import ALLERGEN_TERM_TO_CODES, normalize_allergy_codes
from app.services.quantity_policy import CONTAINER, DEFAULT_POLICY, one_unit_allowed

ID = Field(min_length=1, pattern=r"^\S(?:.*\S)?$")
AMOUNT = r"^[0-9]+(?:\.[0-9]+)?$"
# Shared by unrelated foods ("생크림" and "아이스크림"): only an exact match excludes them.
GENERIC_WORDS = frozenset({"고기", "크림", "가루", "소스"})
# "파" means scallion, never onion. Other one-letter names match the end of a name ("무", "김").
ONE_LETTER_EXCEPTIONS = {"파": ("양파",), "배": ("담배",)}
# Names that hide an allergen: neither the word a user would say nor a reliable product label.
NAME_ALLERGENS = {
    "SOY": (
        "간장", "된장", "청국장", "고추장", "쌈장", "춘장", "콩", "백태", "서리태", "낫토", "두반장",
        "쯔유", "유부", "데리야키", "돈가스소스",
    ),
    "SESAME": ("참기름", "깨", "흑임자"),
    "WHEAT": (
        "간장", "고추장", "쌈장", "춘장", "쯔유", "파스타", "스파게티", "국수", "소면", "중면",
        "우동", "라면", "만두", "수제비", "빵", "바게트", "또띠아", "부침가루", "튀김가루", "어묵",
        "카스텔라", "크래커", "케이크", "박력분", "강력분", "중력분", "전립분", "푸실리",
        "데리야키", "돈가스소스",
    ),
    "EGG": ("마요네즈", "메추리알", "카스텔라", "머랭", "케이크"),
    "MILK": ("요거트", "요구르트", "크림", "카스텔라", "초콜릿", "케이크", "페스토"),
    "PORK": ("베이컨", "소시지", "햄", "살라미", "프로슈토", "삼겹", "족발", "순대", "스팸", "젤라틴"),
    "BEEF": ("사골", "차돌", "양지", "우둔", "우삼겹", "육포", "A갈비"),
    "CHICKEN": ("치킨", "닭"),
    "SQUID": ("한치", "꼴뚜기", "진미채"),
    "SHRIMP": ("대하", "젓갈", "김치"),
    "CRAB": ("꽃게", "대게", "게살", "맛살", "크래미"),
    "SHELLFISH": (
        "바지락", "홍합", "꼬막", "가리비", "관자", "모시조개", "소라", "골뱅이", "재첩", "굴소스", "해물",
    ),
    "OYSTER": ("굴소스",),
    "MUSSEL": ("홍합",),
    "PEACH": ("황도", "백도"),
    "TOMATO": ("케첩",),
}
# "돼지호박" is a zucchini. Perilla is not sesame, as in ALLERGEN_TERM_TO_CODES.
NOT_ALLERGENS = ("호박", "들깨", "들깨가루")


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True)


class Line(Strict):
    lineId: str = ID
    name: str = ID
    semanticId: str = ID
    quantity: str | None = Field(pattern=AMOUNT)
    unit: Literal["g", "ml", "ea"] | None
    tags: list[Literal["CONTAINER", "SUPPORT", "CORE", "ESTIMATED"]]

    @model_validator(mode="after")
    def amount_is_complete(self):
        if (self.quantity is None) != (self.unit is None) or self.quantity and not Decimal(self.quantity):
            raise ValueError("quantity and unit must both be known and positive")
        return self


class Recipe(Strict):
    recipeId: str = ID
    name: str = ID
    baseServings: int = Field(ge=1, le=100)
    servingsBasis: Literal["SOURCE", "ESTIMATED"]
    autoPick: bool
    popularity: float = Field(ge=0, allow_inf_nan=False)
    notPurchased: list[str]
    lines: list[Line] = Field(min_length=1)


class Ingredient(Strict):
    name: str = ID
    words: list[str]
    # CAT-I02 returns at most 100 products and has no next page: more could hide the best package.
    productIds: list[str] = Field(min_length=1, max_length=CatalogCandidateProvider.PAGE_SIZE)


class Product(Strict):
    name: str = ID
    quantity: str | None = Field(pattern=AMOUNT)
    unit: Literal["g", "ml", "ea"] | None
    allergenCodes: list[str]

    @model_validator(mode="after")
    def package_is_complete(self):
        if (self.quantity is None) != (self.unit is None) or self.quantity and not Decimal(self.quantity):
            raise ValueError("package quantity and unit must both be known and positive")
        return self


class Situation(Strict):
    title: str = ID
    recipeIds: list[str]


class Source(Strict):
    formatVersion: Literal["generation-data-v1"]
    catalogVersion: str = ID
    recipes: list[Recipe] = Field(min_length=1)
    ingredients: dict[str, Ingredient]
    products: dict[str, Product]
    situations: list[Situation]
    sourceRecipes: int
    excludedRecipes: dict[str, int]

    @model_validator(mode="after")
    def references_exist(self):
        ids = {recipe.recipeId for recipe in self.recipes}
        if (
            len(ids) != len(self.recipes)
            or any(len({x.lineId for x in r.lines}) != len(r.lines) for r in self.recipes)
            or any(x.semanticId not in self.ingredients for r in self.recipes for x in r.lines)
            or any(p not in self.products for i in self.ingredients.values() for p in i.productIds)
            or any(r not in ids for s in self.situations for r in s.recipeIds)
        ):
            raise ValueError("duplicate or unknown reference")
        return self


def compact(text):
    return "".join(text.split())


def term_in(term, names):
    if len(term) == 1:
        safe = ONE_LETTER_EXCEPTIONS.get(term, ())
        return any(name.endswith(term) and not name.endswith(safe) for name in names)
    return any(
        term in name or (len(name) > 1 and name not in GENERIC_WORDS and term.endswith(name))
        for name in names
    )


class GenerationData:
    """RecipeInputs backed by the private file."""

    def __init__(self, source: Source, policy: str = DEFAULT_POLICY):
        self.source, self.policy = source, policy
        units = self.package_units(frozenset())
        self.recipes = [recipe for recipe in source.recipes if self.countable(recipe.lines, units)]
        self.by_id = {recipe.recipeId: recipe for recipe in self.recipes}
        self.names, self.codes = {}, {}
        for semantic_id, row in source.ingredients.items():
            self.names[semantic_id] = {compact(word) for word in (row.name, *row.words)}
            self.codes[semantic_id] = self.allergens(semantic_id)

    def allergens(self, semantic_id):
        """What the ingredient itself is: from its name, or on half of its product labels."""
        names = {name for name in self.names[semantic_id] if not name.endswith(NOT_ALLERGENS)}
        codes = set()
        for term, values in ALLERGEN_TERM_TO_CODES.items():
            if not term.isascii() and term_in(term, names):
                codes.update(values)
        for code, words in NAME_ALLERGENS.items():
            if any(word in name for word in words for name in names):
                codes.add(code)
        products = [
            set(self.source.products[key].allergenCodes)
            for key in self.source.ingredients[semantic_id].productIds
        ]
        return codes | {
            code for code in set().union(*products)
            if 2 * sum(code in labels for labels in products) >= len(products)
        }

    def package_units(self, rejected):
        """{semantic ID: units its products are sold by}, without the products ruled out."""
        products = self.source.products
        return {
            semantic_id: {products[key].unit for key in row.productIds if key not in rejected} - {None}
            for semantic_id, row in self.source.ingredients.items()
        }

    def countable(self, lines, units):
        """False when the calculation would fail with the products that are left.

        Every known amount needs a product whose package size is known. Where the policy does not
        allow one unit, every line also needs an amount in a unit that some product is sold by.
        """
        strict = {
            line.semanticId for line in lines if not one_unit_allowed(self.policy, line.tags)
        }
        return all(
            line.unit in units[line.semanticId] if line.semanticId in strict
            else units[line.semanticId] or not line.unit or CONTAINER in line.tags
            for line in lines
        )

    def _blocked(self, excludes, allergens):
        """Ingredients that cannot be used under the conditions, and the products ruled out."""
        terms, allergy_codes = excludes | allergens, normalize_allergy_codes(allergens)
        codes = allergy_codes | normalize_allergy_codes(excludes)
        words = {term for term in terms if len(term) > 1}
        rejected = {
            key for key, product in self.source.products.items()
            if allergy_codes & set(product.allergenCodes)
            or any(word in compact(product.name) for word in words)
        } if terms else set()
        return {
            semantic_id for semantic_id, row in self.source.ingredients.items()
            if codes & self.codes[semantic_id]
            or any(term_in(term, self.names[semantic_id]) for term in terms)
            or rejected.issuperset(row.productIds)
        }, rejected

    def _candidates(self, excludes, allergens, blocked, units):
        terms = excludes | allergens
        return [
            recipe for recipe in self.recipes
            if not any(line.semanticId in blocked for line in recipe.lines)
            and self.countable(recipe.lines, units)
            and not any(
                term_in(term, {compact(line.name) for line in recipe.lines}
                        | {compact(name) for name in recipe.notPurchased})
                or len(term) > 1 and term in compact(recipe.name)
                for term in terms
            )
        ]

    def _for_dish(self, dish, recipes, turn):
        for matches in (
            [r for r in recipes if compact(r.name).endswith(dish)],
            [r for r in recipes if dish in compact(r.name)],
        ):
            if matches:
                return self._turn(matches, turn)
        return None

    def _for_situation(self, situation, recipes, turn):
        automatic = [recipe for recipe in recipes if recipe.autoPick]
        pool = {
            key for row in self.source.situations
            if situation and situation in compact(row.title) for key in row.recipeIds
        }
        matches = [recipe for recipe in automatic if recipe.recipeId in pool] or automatic
        return self._turn(matches, turn) if matches else None

    @staticmethod
    def _turn(recipes, turn):
        """The four cards of a request get different recipes when there are enough of them."""
        ranked = sorted(
            recipes, key=lambda r: (r.servingsBasis != "SOURCE", -r.popularity, r.recipeId)
        )
        distinct = list({compact(recipe.name): recipe for recipe in reversed(ranked)}.values())[::-1]
        return distinct[turn % min(len(distinct), len(TYPES))]

    def build(self, card, conditions, mode):
        if mode != "COOK":  # Ready meals are not in the recipe data.
            return None
        excludes = {compact(term) for term in conditions["excludes"]}
        allergens = {compact(term) for term in conditions["allergens"]}
        blocked, rejected = self._blocked(excludes, allergens)
        units = self.package_units(rejected)
        recipes = self._candidates(excludes, allergens, blocked, units)
        turn = TYPES.index(card.type)
        dishes = list(dict.fromkeys(compact(dish) for dish in conditions["dishes"]))
        if dishes:
            selected = [self._for_dish(dish, recipes, turn) for dish in dishes]
        else:
            selected = [self._for_situation(compact(conditions["situation"]), recipes, turn)]
        # Never silently drop or replace a dish the user asked for.
        if any(recipe is None for recipe in selected):
            return None
        selected = list({recipe.recipeId: recipe for recipe in selected}.values())
        # Dishes that can be computed alone may not be together, except under the default policy.
        if not self.countable([line for recipe in selected for line in recipe.lines], units):
            return None
        servings = math.lcm(*(recipe.baseServings for recipe in selected))
        ingredients, linked = [], defaultdict(list)
        for recipe in selected:
            scale = servings // recipe.baseServings
            for line in recipe.lines:
                ingredients.append({
                    "lineId": f"{recipe.recipeId}:{line.lineId}",
                    # CAT-I02 looks the ingredient up by its reviewed name.
                    "name": self.source.ingredients[line.semanticId].name,
                    "semanticId": line.semanticId,
                    "quantity": line.quantity and format(Decimal(line.quantity) * scale, "f"),
                    "unit": line.unit, "pantryEligible": False, "tags": sorted(line.tags),
                })
                if line.unit and CONTAINER not in line.tags:
                    for key in self.source.ingredients[line.semanticId].productIds:
                        if self.source.products[key].unit and line.semanticId not in linked[key]:
                            linked[key].append(line.semanticId)
        return {
            "catalogVersion": self.source.catalogVersion,
            "recipe": {
                "recipeId": "+".join(recipe.recipeId for recipe in selected),
                "baseServings": servings,
                "ingredients": ingredients,
            },
            "packageSpecs": {
                key: {
                    "semanticId": ids[0], "otherSemanticIds": ids[1:], "verified": True,
                    "quantity": self.source.products[key].quantity,
                    "unit": self.source.products[key].unit,
                }
                for key, ids in linked.items() if ids
            },
            "lineRoles": {row["lineId"]: "MAIN" for row in ingredients},
            "quantityPolicy": self.policy,
            "avoid": {
                "allergenCodes": sorted(normalize_allergy_codes(allergens)),
                "terms": sorted(term for term in excludes | allergens if len(term) > 1),
            },
        }


@lru_cache(maxsize=4)
def load_generation_data(path: str, policy: str = DEFAULT_POLICY) -> GenerationData:
    """Raises OSError or ValueError. A pydantic error lists private values, so it is replaced."""
    try:
        source = Source.model_validate(json.loads(Path(path).read_text(encoding="utf-8")))
    except ValueError as error:
        raise ValueError(f"Invalid generation data: {type(error).__name__}") from None
    return GenerationData(source, policy)
