"""Real recipes for generation, read from a private file that never enters this repository.

The file joins recipes, reviewed ingredient names and package sizes for one Catalog version. Format
and build steps: docs/generation-data.md. Products and prices always come from Catalog at run time.
"""

import json
import math
import re
from collections import defaultdict
from decimal import Decimal
from functools import lru_cache
from itertools import zip_longest
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.services.allergens import (
    BROAD_WORDS,
    DIET_WORDS,
    MEAT,
    NAME_ONLY_EXCLUSIONS,
    compact,
    dish_allergen_codes,
    exclusion_codes,
    is_unnamed_cut,
    label_codes,
    name_allergen_codes,
    names_animal,
    normalize_allergy_codes,
    product_has,
    term_in,
    with_covered_foods,
)
from app.services.card_jobs import TYPES
from app.services.combination_catalog import CatalogCandidateProvider
from app.services.quantity_policy import (
    CONTAINER,
    DEFAULT_POLICY,
    one_unit_allowed,
    pantry_eligible,
)
from app.services.ready_meals import ReadyMeal, ReadyMeals
from app.services.situations import (
    CAMPAIGN_FITS,
    DISH_ENDING,
    DISH_GROUPS,
    DISH_KINDS,
    MADE_OF,
    find_situation,
)

ID = Field(min_length=1, pattern=r"^\S(?:.*\S)?$")
AMOUNT = r"^[0-9]+(?:\.[0-9]+)?$"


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
    # Catalog is asked for all of them in one request.
    productIds: list[str] = Field(min_length=1, max_length=CatalogCandidateProvider.BATCH_SIZE)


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
    # Meal kits and prepared food for 조리모드. Files made before WBS 3.4.7 have none.
    readyMeals: list[ReadyMeal] = []

    @model_validator(mode="after")
    def references_exist(self):
        ids = {recipe.recipeId for recipe in self.recipes}
        if (
            len(ids) != len(self.recipes)
            or any(len({x.lineId for x in r.lines}) != len(r.lines) for r in self.recipes)
            or any(x.semanticId not in self.ingredients for r in self.recipes for x in r.lines)
            or any(p not in self.products for i in self.ingredients.values() for p in i.productIds)
            or any(r not in ids for s in self.situations for r in s.recipeIds)
            or len({meal.productId for meal in self.readyMeals}) != len(self.readyMeals)
        ):
            raise ValueError("duplicate or unknown reference")
        return self


class GenerationData:
    """RecipeInputs backed by the private file."""

    def __init__(self, source: Source, policy: str = DEFAULT_POLICY):
        self.source, self.policy = source, policy
        self.ready = (
            ReadyMeals(source.readyMeals, source.catalogVersion, policy) if source.readyMeals else None
        )
        units = self.package_units(frozenset())
        self.recipes = [recipe for recipe in source.recipes if self.countable(recipe.lines, units)]
        self.by_id = {recipe.recipeId: recipe for recipe in self.recipes}
        # Some sources leave out an ingredient that the dish name gives away ("꼬막무침").
        self.recipe_codes = {
            recipe.recipeId: dish_allergen_codes(recipe.name) | name_allergen_codes(
                [*recipe.notPurchased, *(line.name for line in recipe.lines)]
            )
            for recipe in self.recipes
        }
        self.food_names = {compact(x) for i in source.ingredients.values() for x in (i.name, *i.words)}
        self.names, self.named, self.codes = {}, {}, {}
        for semantic_id, row in source.ingredients.items():
            self.names[semantic_id] = {compact(word) for word in (row.name, *row.words)}
            # As written: the spaces show where one food ends ("비건면과 새우소스").
            words = [word for word in (row.name, *row.words) if compact(word) not in BROAD_WORDS]
            self.named[semantic_id] = name_allergen_codes(words)
            if is_unnamed_cut(words):  # "등심": only its products tell which meat it is.
                unnamed = [key for key in row.productIds if not names_animal(source.products[key].name)]
                self.named[semantic_id] |= self.labeled(unnamed) & set(MEAT)
            self.codes[semantic_id] = self.named[semantic_id] | self.labeled(row.productIds)

        self.linked = {key: [] for key in source.products}
        for row in source.ingredients.values():
            for key in row.productIds:
                self.linked[key].append(row.name)

    def purchases(self):
        """{semantic ID: row with name and productIds} of everything a job can ask Catalog for."""
        return self.source.ingredients | (self.ready.links() if self.ready else {})

    def labeled(self, product_ids):
        """Allergens on at least half of the product labels."""
        products = [set(self.source.products[key].allergenCodes) for key in product_ids]
        return {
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
        excludes = with_covered_foods(excludes)
        terms, allergy_codes = excludes | allergens, label_codes(excludes, allergens)
        excluded = exclusion_codes(excludes)
        codes = allergy_codes | excluded - NAME_ONLY_EXCLUSIONS
        said, name_codes = self._in_names(excludes, allergens)
        rejected = {
            key for key, product in self.source.products.items()
            if allergy_codes & set(product.allergenCodes)
            or product_has(
                product.name, self.linked[key], said, name_codes, product.allergenCodes
            )
        } if terms else set()
        return {
            semantic_id for semantic_id, row in self.source.ingredients.items()
            if codes & self.codes[semantic_id]
            or excluded & self.named[semantic_id]
            or any(term_in(term, self.names[semantic_id]) for term in terms - DIET_WORDS)
            or rejected.issuperset(row.productIds)
        }, rejected

    @staticmethod
    def _in_names(excludes, allergens):
        """What to look for in product names: the user's words and the codes they stand for."""
        said = (with_covered_foods(excludes) | allergens) - DIET_WORDS
        return said, normalize_allergy_codes(allergens) | exclusion_codes(excludes)

    def _dishes_out(self, excludes):
        """Excluded words that name a dish. "불고기 말고" must not rule out beef cut for 불고기."""
        return {
            term for term in excludes
            if term in DISH_KINDS or DISH_ENDING.search(term) and term not in self.food_names
        }

    def _candidates(self, excludes, allergens, blocked, units):
        terms = (with_covered_foods(excludes) | allergens) - DIET_WORDS
        codes = normalize_allergy_codes(allergens) | exclusion_codes(excludes)
        return [
            recipe for recipe in self.recipes
            if not any(line.semanticId in blocked for line in recipe.lines)
            and not codes & self.recipe_codes[recipe.recipeId]
            and self.countable(recipe.lines, units)
            and not any(
                term_in(term, {compact(line.name) for line in recipe.lines}
                        | {compact(name) for name in recipe.notPurchased})
                or len(term) > 1 and term in compact(recipe.name)
                for term in terms
            )
        ]

    def _for_dish(self, dish, recipes, turn):
        if dish in DISH_GROUPS:
            rows = self._from_menus(DISH_GROUPS[dish], recipes)
            return self._turn(rows, turn) if rows else None
        if len(dish) > 3 and dish.endswith("요리"):  # "전복 요리" is any dish named after 전복.
            dish = dish.removesuffix("요리")
        named = [r for r in recipes if dish in compact(r.name)]
        ending = [r for r in named if compact(r.name).endswith(dish)]
        # "짜장면" means the plain one, and one without noodles only when nothing else is left.
        complete = [[r for r in matches if self._complete(dish, r)] for matches in (ending, named)]
        for matches in (*complete, ending, named):
            if matches:
                plain_first = sorted(self._ranked(matches), key=lambda r: compact(r.name) != dish)
                return self._turn(plain_first, turn)
        return None

    def _for_situation(self, situation, recipes, turn):
        """The dishes of one card, or None. A card has one dish unless the situation asks for more.

        Then there are only as many different cards as full sets of dishes.
        """
        known, rows = find_situation(situation), self._distinct(self._situation_recipes(situation, recipes))
        size = known.dishes_per_card if known else 1
        count = min(len(rows) // size, len(TYPES))
        return rows[turn % count :: count][:size] if count else None

    def _for_campaign(self, campaign, situation, recipes):
        """A dish of the 기획전 that the other three cards do not have, or None."""
        known = find_situation(situation)
        if not known or known.label not in CAMPAIGN_FITS:
            return None
        others = {
            compact(recipe.name) for turn in range(len(TYPES) - 1)
            for recipe in self._for_situation(situation, recipes, turn) or ()
        }
        rows = self._distinct(self._from_menus(find_situation(campaign).menus, recipes))
        return next(([row] for row in rows if compact(row.name) not in others), None)

    def _situation_recipes(self, situation, recipes):
        """Recipes that fit the situation, best first."""
        known = find_situation(situation)
        # A cake is never suggested on its own (autoPick), but a birthday asks for one.
        chosen = self._from_menus(known.menus if known else (), recipes)
        if known and known.baking:  # A meal is no answer to "I want to bake".
            return chosen
        automatic = [
            recipe for recipe in recipes
            if recipe.autoPick and self._made_of(compact(recipe.name), recipe)
        ]
        title = compact(situation)
        pool = {
            key for row in self.source.situations
            if title and title in compact(row.title) for key in row.recipeIds
        }
        chosen += self._ranked(recipe for recipe in automatic if recipe.recipeId in pool)
        return chosen + self._ranked(automatic)

    def _from_menus(self, menus, recipes):
        """One dish per entry first, then the next best of the same entries."""
        options = [[row for word in menu for row in self._for_menu(word, recipes)] for menu in menus]
        return [row for place in zip_longest(*options) for row in place if row is not None]

    def _for_menu(self, word, recipes):
        """Recipes for a dish of the situation: the plain one, then the ones fit to be suggested."""
        found = [
            recipe for recipe in self._ranked(recipes)
            if compact(recipe.name).endswith(word) and self._complete(word, recipe)
        ]
        return sorted(found, key=lambda r: (compact(r.name) != word, not r.autoPick))

    def _complete(self, dish, recipe):
        """Has the food of the dish asked for and of its own name: 참치계란말이 needs 참치 too."""
        return self._made_of(dish, recipe) and self._made_of(compact(recipe.name), recipe)

    @staticmethod
    def _made_of(dish, recipe):
        """False when the source left out the food that makes the dish, like the pasta of a 파스타.

        A dish is named by the end of its name (치킨무 is no 치킨), a food like 참치 anywhere in it.
        """
        needed = [
            re.compile(food) for name, food in MADE_OF.items()
            if dish.endswith(name) and not (name == "수육" and dish.endswith("탕수육"))
            or name == food and name in dish
        ]
        return all(any(food.search(compact(line.name)) for line in recipe.lines) for food in needed)

    @staticmethod
    def _ranked(recipes):
        return sorted(
            recipes, key=lambda r: (r.servingsBasis != "SOURCE", -r.popularity, r.recipeId)
        )

    @staticmethod
    def _distinct(ranked):
        distinct = {}
        for recipe in ranked:
            distinct.setdefault(compact(recipe.name), recipe)
        return list(distinct.values())

    def _turn(self, ranked, turn):
        """The four cards of a request get different recipes when there are enough of them."""
        rows = self._distinct(ranked)
        return rows[turn % min(len(rows), len(TYPES))]

    def _selected(self, card_type, conditions, mode, campaign=None):
        """The recipes behind one card and the conditions used, or None."""
        if mode != "COOK":  # A ready meal is chosen when its card is made (ReadyMeals).
            return None
        excludes = {compact(term) for term in conditions["excludes"]}
        allergens = {compact(term) for term in conditions["allergens"]}
        dishes_out = self._dishes_out(excludes)
        # "떡", "빵" and "면" are a dish and an ingredient at once, so they count as both.
        excludes = {term for term in excludes if term not in dishes_out or term in self.food_names}
        blocked, rejected = self._blocked(excludes, allergens)
        units = self.package_units(rejected)
        recipes = [
            recipe for recipe in self._candidates(excludes, allergens, blocked, units)
            if not any(
                compact(recipe.name).endswith(DISH_KINDS.get(term, term))
                or len(term) > 1 and term in compact(recipe.name)
                for term in dishes_out
            )
        ]
        # The 기획전 card gives its place to the other cards, so they keep the first dishes.
        order = sorted(TYPES, key=lambda kind: kind == "SEASON") if campaign else TYPES
        turn = order.index(card_type)
        dishes = list(dict.fromkeys(compact(dish) for dish in conditions["dishes"]))
        if campaign and card_type == "SEASON":  # Never instead of a dish the user asked for.
            selected = (
                None if dishes else self._for_campaign(campaign, conditions["situation"], recipes)
            ) or [None]
        elif dishes:
            selected = [self._for_dish(dish, recipes, turn) for dish in dishes]
            known = find_situation(conditions["situation"])
            if None in selected and known and known.baking:
                # Bake the requested dishes that are possible. Only when none is (no vegan cake
                # exists), offer another one. The card title names the dish.
                selected = (
                    [recipe for recipe in selected if recipe]
                    or self._for_situation(conditions["situation"], recipes, turn) or [None]
                )
        else:
            selected = self._for_situation(conditions["situation"], recipes, turn) or [None]
        # Never silently drop or replace a dish the user asked for.
        if any(recipe is None for recipe in selected):
            return None
        selected = list({recipe.recipeId: recipe for recipe in selected}.values())
        # Dishes that can be computed alone may not be together, except under the default policy.
        if not self.countable([line for recipe in selected for line in recipe.lines], units):
            return None
        return selected, excludes, allergens

    def menu(self, card_type, conditions, mode, campaign=None):
        """Dish names for the card text. build() picks the same recipes for the same card."""
        found = self._selected(card_type, conditions, mode, campaign)
        return ", ".join(recipe.name for recipe in found[0]) if found else None

    def dishes(self, card_type, conditions, mode, campaign=None):
        """(recipe id, name, foods) of the dishes behind a card, for its image."""
        found = self._selected(card_type, conditions, mode, campaign)
        return [
            (recipe.recipeId, recipe.name, [line.name for line in recipe.lines])
            for recipe in (found[0] if found else ())
        ]

    def build(self, card, conditions, mode):
        if mode == "PREPARED":
            return self.ready.build(getattr(card, "meals", ()), conditions) if self.ready else None
        found = self._selected(card.type, conditions, mode, getattr(card, "campaign", None))
        if found is None:
            return None
        selected, excludes, allergens = found
        said, name_codes = self._in_names(excludes, allergens)
        servings = math.lcm(*(recipe.baseServings for recipe in selected))
        ingredients, linked = [], defaultdict(list)
        for recipe in selected:
            scale = servings // recipe.baseServings
            for line in recipe.lines:
                ingredients.append({
                    "lineId": f"{recipe.recipeId}:{line.lineId}",
                    "name": self.source.ingredients[line.semanticId].name,
                    "semanticId": line.semanticId,
                    "quantity": line.quantity and format(Decimal(line.quantity) * scale, "f"),
                    "unit": line.unit, "pantryEligible": pantry_eligible(line.tags),
                    "tags": sorted(line.tags),
                })
                if line.unit and CONTAINER not in line.tags:
                    for key in self.source.ingredients[line.semanticId].productIds:
                        if self.source.products[key].unit and line.semanticId not in linked[key]:
                            linked[key].append(line.semanticId)
        return {
            "catalogVersion": self.source.catalogVersion,
            "recipeNames": [recipe.name for recipe in selected],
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
                "allergenCodes": sorted(label_codes(excludes, allergens)),
                "terms": sorted(said),
                "nameCodes": sorted(name_codes),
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
